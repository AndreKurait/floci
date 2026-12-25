#define _GNU_SOURCE
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <time.h>
#include <unistd.h>

/*
 * The kernel's /proc/stat, /proc/loadavg, /proc/meminfo, /proc/swaps and /proc/diskstats are those of the whole
 * machine, so a program that watches its EC2 instance would take what all containers use for the instance's own. Floci
 * makes a directory here for each instance, with the five files that Docker lays over the kernel's, a file that names
 * the instance's container, one that says where and how large its swap space is, if it has one, and a directory
 * "volumes" with an empty file for each volume that it has as a loop device. This program keeps the five current from
 * the cgroup v2 of that container and from what the kernel counts on those devices. Docker lays the directory "block"
 * over /sys/block in the same way, which has every disk of the machine. Here it has those of the instance.
 */
#define INSTANCES "/instances"
#define FILES 5
/* An instance of an earlier Floci lacks the files from this one on. */
#define LATER_FILES 3
#define IDENTIFIER 64
#define HEXADECIMAL "0123456789abcdef"

struct instance {
    struct instance *next;
    char name[NAME_MAX + 1];
    int present, files[FILES], lengths[FILES];
    /* The cgroup's files, or -1 while the container does not run. */
    int cpu_max, cpu_stat, memory_max, memory_current, memory_stat, swap_current;
    DIR *volumes;
    char swap_device[IDENTIFIER];
    /* In KiB, 0 for none. */
    unsigned long long swap;
    long boot_time;
    double booted, averages[3], counted_at, counted_use;
    unsigned long long cpus, idle;
};

static long clock_ticks;
/* Counts the rounds of a second. */
static int beat;

/* What a file holds now, or nothing if it cannot be read. */
static const char *contents(int file, char *text, size_t size) {
    ssize_t length = pread(file, text, size - 1, 0);
    text[length < 0 ? 0 : length] = '\0';
    return text;
}

static const char *contents_of(int directory, const char *name, char *text, size_t size) {
    int file = openat(directory, name, O_RDONLY | O_CLOEXEC);
    contents(file, text, size);
    if (file >= 0) {
        close(file);
    }
    return text;
}

/* The number behind a name that starts a line, as in "usage_usec 1234", or 0. */
static unsigned long long number(const char *text, const char *name) {
    size_t length = strlen(name);
    for (const char *line = text; line != NULL; line = strchr(line, '\n')) {
        line += *line == '\n';
        if (strncmp(line, name, length) == 0 && line[length] == ' ') {
            return strtoull(line + length, NULL, 10);
        }
    }
    return 0;
}

static double seconds(clockid_t clock) {
    struct timespec now;
    clock_gettime(clock, &now);
    return (double)now.tv_sec + (double)now.tv_nsec / 1e9;
}

/* What the instance's CPUs did not use of the time since boot is idle. */
static int cpu_times(struct instance *instance, char *text, size_t size) {
    char read[4096];
    unsigned long long quota, period, tick = 1000000ULL / (unsigned long long)clock_ticks;
    unsigned long long cpus = (unsigned long long)sysconf(_SC_NPROCESSORS_ONLN);
    /* Docker sets the limits a moment after it has made the cgroup. */
    if (sscanf(contents(instance->cpu_max, read, sizeof(read)), "%llu %llu", &quota, &period) == 2) {
        cpus = (quota + period - 1) / period;
    }
    if (instance->cpus != cpus) {
        instance->cpus = cpus;
        instance->idle = 0;
    }
    const char *used = contents(instance->cpu_stat, read, sizeof(read));
    unsigned long long user = number(used, "user_usec") / tick, system = number(used, "system_usec") / tick;
    unsigned long long all = (unsigned long long)((seconds(CLOCK_BOOTTIME) - instance->booted)
                                                  * (double)cpus * (double)clock_ticks);
    /* An instance can use a little more than its share for a moment. Idle time never goes back all the same. */
    instance->idle = all > user + system + instance->idle ? all - user - system : instance->idle;
    int length = snprintf(text, size, "cpu  %llu 0 %llu %llu 0 0 0 0 0 0\n", user, system, instance->idle);
    for (unsigned long long cpu = 0; cpu < cpus; cpu++) {
        length += snprintf(text + length, size - (size_t)length, "cpu%llu %llu 0 %llu %llu 0 0 0 0 0 0\n",
                           cpu, user / cpus, system / cpus, instance->idle / cpus);
    }
    return length + snprintf(text + length, size - (size_t)length,
                             "intr 0\nctxt 0\nbtime %ld\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n",
                             instance->boot_time);
}

/* The kernel averages every five seconds how many tasks run or wait. No cgroup counts them, so the CPUs in use do. */
static int load_averages(struct instance *instance, char *text, size_t size) {
    static const double kept[] = {0.9200444146, 0.9834714538, 0.9944598480};
    double now = seconds(CLOCK_BOOTTIME), since = now - instance->counted_at;
    if (since >= 5) {
        char read[4096];
        double use = (double)number(contents(instance->cpu_stat, read, sizeof(read)), "usage_usec") / 1e6;
        for (int each = 0; each < 3; each++) {
            instance->averages[each] *= kept[each];
            instance->averages[each] += (use - instance->counted_use) / since * (1 - kept[each]);
        }
        instance->counted_at = now;
        instance->counted_use = use;
    }
    return snprintf(text, size, "%.2f %.2f %.2f 1/1 1\n", instance->averages[0], instance->averages[1],
                    instance->averages[2]);
}

static unsigned long long machine_memory(void) {
    return (unsigned long long)sysconf(_SC_PHYS_PAGES) * (unsigned long long)sysconf(_SC_PAGESIZE);
}

/* In KiB. Docker lets the container have no more swap than this, whatever swap the machine has. */
static unsigned long long swap_used(struct instance *instance) {
    char read[32];
    unsigned long long used = strtoull(contents(instance->swap_current, read, sizeof(read)), NULL, 10) / 1024;
    return used < instance->swap ? used : instance->swap;
}

static int memory_sizes(struct instance *instance, char *text, size_t size) {
    char read[8192];
    unsigned long long limit = strtoull(contents(instance->memory_max, read, sizeof(read)), NULL, 10);
    unsigned long long total = limit != 0 ? limit : machine_memory();
    unsigned long long used = strtoull(contents(instance->memory_current, read, sizeof(read)), NULL, 10);
    unsigned long long unused = total > used ? total - used : 0;
    const char *kinds = contents(instance->memory_stat, read, sizeof(read));
    unsigned long long active_file = number(kinds, "active_file"), inactive_file = number(kinds, "inactive_file");
    unsigned long long reclaimable = number(kinds, "slab_reclaimable");
    const struct { const char *name; unsigned long long bytes; } lines[] = {
        {"MemTotal:", total},
        {"MemFree:", unused},
        {"MemAvailable:", unused + active_file + inactive_file + reclaimable},
        {"Buffers:", 0},
        {"Cached:", number(kinds, "file")},
        {"SwapCached:", 0},
        {"Active:", number(kinds, "active_anon") + active_file},
        {"Inactive:", number(kinds, "inactive_anon") + inactive_file},
        {"SwapTotal:", instance->swap * 1024},
        {"SwapFree:", (instance->swap - swap_used(instance)) * 1024},
        {"Dirty:", number(kinds, "file_dirty")},
        {"AnonPages:", number(kinds, "anon")},
        {"Mapped:", number(kinds, "file_mapped")},
        {"Shmem:", number(kinds, "shmem")},
        {"Slab:", number(kinds, "slab")},
        {"SReclaimable:", reclaimable},
    };
    int length = 0;
    for (size_t each = 0; each < sizeof(lines) / sizeof(lines[0]); each++) {
        length += snprintf(text + length, size - (size_t)length, "%-15s %8llu kB\n", lines[each].name,
                           lines[each].bytes / 1024);
    }
    return length;
}

/* With the kernel's columns. The first swap space of a machine has priority -2. */
static int swap_spaces(struct instance *instance, char *text, size_t size) {
    int length = snprintf(text, size, "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n");
    if (instance->swap > 0) {
        unsigned long long used = swap_used(instance);
        length += snprintf(text + length, size - (size_t)length, "%-40spartition\t%llu%s\t%llu%s\t-2\n",
                           instance->swap_device, instance->swap, instance->swap < 10000000 ? "\t" : "",
                           used, used < 10000000 ? "\t" : "");
    }
    return length;
}

/* Which volume each loop device of the machine holds, or what else it is there for. */
static struct {
    char volume[IDENTIFIER];
    unsigned int number;
} loops[4096];
static size_t loop_count;

static void find_loops(void) {
    char path[NAME_MAX + 32], file[PATH_MAX];
    DIR *disks = opendir("/sys/block");
    loop_count = 0;
    for (struct dirent *disk; disks != NULL && loop_count < sizeof(loops) / sizeof(loops[0])
                              && (disk = readdir(disks)) != NULL;) {
        if (sscanf(disk->d_name, "loop%u", &loops[loop_count].number) == 1) {
            snprintf(path, sizeof(path), "/sys/block/%s/loop/backing_file", disk->d_name);
            /* Floci keeps each volume in a file with its name. */
            const char *name = strrchr(contents_of(AT_FDCWD, path, file, sizeof(file)), '/');
            loop_count += name != NULL && sscanf(name, "/%63[^.].raw", loops[loop_count].volume) == 1;
        }
    }
    if (disks != NULL) {
        closedir(disks);
    }
}

/*
 * The name of a root volume and its line. Its files are the container's, and Docker keeps them on a disk that all
 * containers share, so it has the name of that disk and counts nothing. Both are empty for a file system that lies on
 * no one disk.
 */
static char root_name[NAME_MAX + 1], root_volume[NAME_MAX + 64];

static void name_root_volume(int instances) {
    char path[NAME_MAX + 32], disk[PATH_MAX], numbers[32];
    unsigned int first, second;
    struct stat found;
    if (fstat(instances, &found) != 0) {
        return;
    }
    snprintf(path, sizeof(path), "/sys/dev/block/%u:%u", major(found.st_dev), minor(found.st_dev));
    if (realpath(path, disk) == NULL) {
        return;
    }
    char *name = strrchr(disk, '/') + 1;
    snprintf(path, sizeof(path), "/sys/class/block/%.*s/partition", NAME_MAX, name);
    if (access(path, F_OK) == 0) {
        /* A partition lies in the directory of its disk. */
        name[-1] = '\0';
        name = strrchr(disk, '/') + 1;
    }
    snprintf(path, sizeof(path), "/sys/class/block/%.*s/dev", NAME_MAX, name);
    if (sscanf(contents_of(AT_FDCWD, path, numbers, sizeof(numbers)), "%u:%u", &first, &second) == 2) {
        snprintf(root_name, sizeof(root_name), "%.*s", NAME_MAX, name);
        snprintf(root_volume, sizeof(root_volume), "%4u %7u %s 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0\n", first, second,
                 root_name);
    }
}

/* The numbers of the loop devices that hold the instance's other volumes now. */
static unsigned int held[sizeof(loops) / sizeof(loops[0])];

static size_t find_held(struct instance *instance) {
    size_t count = 0;
    if (instance->volumes == NULL) {
        return count;
    }
    rewinddir(instance->volumes);
    for (struct dirent *volume; (volume = readdir(instance->volumes)) != NULL;) {
        for (size_t each = 0; each < loop_count && count < sizeof(held) / sizeof(held[0]); each++) {
            if (strcmp(loops[each].volume, volume->d_name) == 0) {
                held[count++] = loops[each].number;
            }
        }
    }
    return count;
}

/* The root volume's line, and the kernel's about those devices. */
static int disk_counters(struct instance *instance, char *text, size_t size) {
    char path[64], counters[512];
    int length = snprintf(text, size, "%s", root_volume);
    size_t count = find_held(instance);
    for (size_t each = 0; each < count; each++) {
        snprintf(path, sizeof(path), "/sys/block/loop%u/stat", held[each]);
        contents_of(AT_FDCWD, path, counters, sizeof(counters));
        if (counters[0] != '\0') {
            length += snprintf(text + length, size - (size_t)length, "   7 %7u loop%u %s", held[each], held[each],
                               counters);
        }
    }
    return length;
}

/* The directory of a root volume, with nothing in it but its counters. */
static void list_root_volume(int disks) {
    static const char unused[] = "0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0\n";
    if (root_name[0] == '\0' || mkdirat(disks, root_name, 0755) != 0) {
        return;
    }
    int directory = openat(disks, root_name, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int counters = openat(directory, "stat", O_WRONLY | O_CREAT | O_CLOEXEC, 0444);
    if (counters < 0 || write(counters, unused, sizeof(unused) - 1) < 0) {
        perror("An instance does not see its root volume");
    }
    close(counters);
    close(directory);
}

/* A link for each other volume, as the kernel has it in /sys/block, and none for one that has gone. */
static void list_disks(struct instance *instance, int directory) {
    char name[NAME_MAX + 1], target[NAME_MAX + 32];
    DIR *disks = fdopendir(openat(directory, "block", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (disks == NULL) {
        /* An instance of an earlier Floci. */
        return;
    }
    list_root_volume(dirfd(disks));
    size_t count = find_held(instance);
    for (struct dirent *disk; (disk = readdir(disks)) != NULL;) {
        unsigned int number = 0;
        int gone = sscanf(disk->d_name, "loop%u", &number) == 1;
        for (size_t each = 0; each < count; each++) {
            gone = gone && held[each] != number;
        }
        if (gone) {
            unlinkat(dirfd(disks), disk->d_name, 0);
        }
    }
    for (size_t each = 0; each < count; each++) {
        snprintf(name, sizeof(name), "loop%u", held[each]);
        snprintf(target, sizeof(target), "../devices/virtual/block/%s", name);
        /* Most of them are there already. */
        symlinkat(target, dirfd(disks), name);
    }
    closedir(disks);
}

/* A program compares counters over a moment, so those are written ten times a second and the others once. */
static const struct {
    const char *name;
    int (*write)(struct instance *, char *, size_t);
    int counts;
} own_files[FILES] = {{"stat", cpu_times, 1}, {"loadavg", load_averages, 0}, {"meminfo", memory_sizes, 0},
                      {"swaps", swap_spaces, 0}, {"diskstats", disk_counters, 1}};

/*
 * Goes to the cgroup of a container and returns whether there is one, as there is while the container runs. Docker
 * names the cgroups of all its containers alike, so it is this program's own with the other identifier in it.
 */
static int enter_cgroup(const char *container) {
    char own[PATH_MAX], *identifier = NULL;
    contents_of(AT_FDCWD, "/proc/self/cgroup", own, sizeof(own));
    own[strcspn(own, "\n")] = '\0';
    for (char *at = own; *at != '\0'; at++) {
        identifier = strspn(at, HEXADECIMAL) == IDENTIFIER ? at : identifier;
    }
    if (identifier == NULL || strncmp(own, "0::/", 4) != 0 || chdir("/sys/fs/cgroup") != 0) {
        fprintf(stderr, "No cgroup v2 that names this program's container: %s\n", own);
        exit(EXIT_FAILURE);
    }
    if (container != NULL) {
        memcpy(identifier, container, IDENTIFIER);
    }
    return chdir(own + 4) == 0;
}

static int find_cgroup(struct instance *instance, int directory) {
    char container[IDENTIFIER + 16], swap[IDENTIFIER + 24];
    instance->swap = 0;
    sscanf(contents_of(directory, "swap", swap, sizeof(swap)), "%63s %llu", instance->swap_device, &instance->swap);
    contents_of(directory, "container", container, sizeof(container));
    if (strspn(container, HEXADECIMAL) != IDENTIFIER || !enter_cgroup(container)) {
        return 0;
    }
    instance->cpu_max = open("cpu.max", O_RDONLY | O_CLOEXEC);
    instance->cpu_stat = open("cpu.stat", O_RDONLY | O_CLOEXEC);
    instance->memory_max = open("memory.max", O_RDONLY | O_CLOEXEC);
    instance->memory_current = open("memory.current", O_RDONLY | O_CLOEXEC);
    instance->memory_stat = open("memory.stat", O_RDONLY | O_CLOEXEC);
    instance->swap_current = open("memory.swap.current", O_RDONLY | O_CLOEXEC);
    instance->volumes = fdopendir(openat(directory, "volumes", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    /* A guest with a clock of its own has booted now. The processes of any other count from the machine's boot. */
    double now = seconds(CLOCK_BOOTTIME);
    instance->booted = strstr(container, " own-clock") != NULL ? now : 0;
    instance->boot_time = (long)(seconds(CLOCK_REALTIME) - now + instance->booted);
    instance->cpus = 0;
    memset(instance->averages, 0, sizeof(instance->averages));
    instance->counted_at = now;
    instance->counted_use = 0;
    return instance->cpu_stat >= 0;
}

/*
 * In place and in one call, so that no reader finds half of it. Blanks at the end of the last line fill up what the last
 * one had more: the kernel has no empty line in these files, and Python's psutil fails on one in /proc/meminfo.
 */
static void refresh(struct instance *instance, int each) {
    /* Room for a line of about 60 bytes for each of the 8,192 CPUs that a Linux kernel can have at most. */
    static char text[1 << 20];
    int length = own_files[each].write(instance, text, sizeof(text));
    if (length == 0) {
        /* The last volume has gone. */
        if (instance->lengths[each] > 0 && ftruncate(instance->files[each], 0) == 0) {
            instance->lengths[each] = 0;
        }
        return;
    }
    for (; length < instance->lengths[each]; length++) {
        text[length - 1] = ' ';
        text[length] = '\n';
    }
    if (pwrite(instance->files[each], text, (size_t)length, 0) == length) {
        instance->lengths[each] = length;
    }
}

static void close_all(struct instance *instance) {
    int *const files[] = {&instance->files[0], &instance->files[1], &instance->files[2], &instance->files[3],
                          &instance->files[4], &instance->cpu_max, &instance->cpu_stat, &instance->memory_max,
                          &instance->memory_current, &instance->memory_stat, &instance->swap_current};
    for (size_t each = 0; each < sizeof(files) / sizeof(files[0]); each++) {
        if (*files[each] >= 0) {
            close(*files[each]);
        }
        *files[each] = -1;
    }
    if (instance->volumes != NULL) {
        closedir(instance->volumes);
        instance->volumes = NULL;
    }
}

static void keep_current(struct instance *instance, int directory) {
    struct stat found;
    char first;
    if (instance->cpu_stat >= 0 && pread(instance->cpu_stat, &first, 1, 0) != 1) {
        /* The container has stopped. The next one gets another cgroup, and other files if Floci made it anew. */
        close_all(instance);
    }
    for (int each = 0; each < FILES; each++) {
        if (instance->files[each] < 0) {
            instance->files[each] = openat(directory, own_files[each].name, O_WRONLY | O_CLOEXEC);
            if (instance->files[each] < 0 && each >= LATER_FILES) {
                continue;
            }
            if (instance->files[each] < 0 || fstat(instance->files[each], &found) != 0) {
                return;
            }
            instance->lengths[each] = (int)found.st_size;
        }
    }
    int started = instance->cpu_stat < 0;
    if (!started || find_cgroup(instance, directory)) {
        for (int each = 0; each < FILES; each++) {
            if (instance->files[each] >= 0 && (own_files[each].counts || beat == 0 || started)) {
                refresh(instance, each);
            }
        }
        if (beat == 0 || started) {
            list_disks(instance, directory);
        }
    }
}

static struct instance *remembered(struct instance **instances, const char *name) {
    for (struct instance *each = *instances; each != NULL; each = each->next) {
        if (strcmp(each->name, name) == 0) {
            return each;
        }
    }
    struct instance *added = calloc(1, sizeof(*added));
    if (added == NULL) {
        perror("Cannot keep the usage of another instance");
        exit(EXIT_FAILURE);
    }
    snprintf(added->name, sizeof(added->name), "%s", name);
    added->files[0] = added->files[1] = added->files[2] = added->files[3] = added->files[4] = -1;
    added->cpu_max = added->cpu_stat = added->memory_max = added->memory_current = added->memory_stat = -1;
    added->swap_current = -1;
    added->next = *instances;
    return *instances = added;
}

int main(int count, char **arguments) {
    struct instance *instances = NULL;
    if (count == 2 && strcmp(arguments[1], "check") == 0) {
        /* Whether it works on this machine, and the size of an instance that has no limits. */
        printf("%ld %llu\n", sysconf(_SC_NPROCESSORS_ONLN), machine_memory() / 1024);
        return enter_cgroup(NULL) ? EXIT_SUCCESS : EXIT_FAILURE;
    }
    signal(SIGTERM, _exit);
    clock_ticks = sysconf(_SC_CLK_TCK);
    DIR *all = opendir(INSTANCES);
    if (all == NULL) {
        perror("Cannot list the instances");
        return EXIT_FAILURE;
    }
    name_root_volume(dirfd(all));
    for (;;) {
        if (beat == 0) {
            find_loops();
        }
        rewinddir(all);
        for (struct dirent *entry = readdir(all); entry != NULL; entry = readdir(all)) {
            if (entry->d_name[0] != '.') {
                remembered(&instances, entry->d_name)->present = 1;
            }
        }
        for (struct instance **link = &instances; *link != NULL;) {
            struct instance *instance = *link;
            int directory = instance->present
                    ? openat(dirfd(all), instance->name, O_PATH | O_DIRECTORY | O_CLOEXEC) : -1;
            instance->present = 0;
            if (directory >= 0) {
                keep_current(instance, directory);
                close(directory);
                link = &instance->next;
            } else {
                *link = instance->next;
                close_all(instance);
                free(instance);
            }
        }
        beat = (beat + 1) % 10;
        usleep(100000);
    }
}
