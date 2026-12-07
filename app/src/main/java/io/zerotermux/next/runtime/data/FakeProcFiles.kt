package io.zerotermux.next.runtime.data

import io.zerotermux.next.runtime.FAKE_KERNEL_RELEASE
import io.zerotermux.next.runtime.FAKE_KERNEL_VERSION

/**
 * Stands in for the /proc and /sys files Android's SELinux policy denies apps,
 * following proot-distro's fake_sysdata_bindings list. The caller writes
 * [contents] into the directory [sysdataDir] returns and PRoot's launch binds
 * them into the guest; the guest can write the files (binds are read-write), so
 * rewriting them on each launch keeps the values honest. chroot-ng synthesizes
 * the same files in-process and needs none of this.
 */
internal object FakeProcFiles {

    /** The sysdata directory belonging to a rootfs: a sibling named "sysdata". */
    fun sysdataDir(rootfs: String): String {
        require(rootfs.startsWith("/")) { "rootfs must be an absolute path: $rootfs" }
        return "${rootfs.substringBeforeLast('/')}/sysdata"
    }

    /** File name to content for every fake entry, in bind order. */
    fun contents(cpuIds: List<Int>): Map<String, String> {
        val cpus = cpuIds.ifEmpty { listOf(0) }
        return entries.associate { it.name to it.content(cpus) }
    }

    /**
     * PRoot -b arguments mounting the sysdata directory over the guest paths.
     * The caller must create <dir>/sys_empty as an empty directory and write
     * every file [contents] returns.
     */
    fun binds(sysdataDir: String): List<String> {
        val args = mutableListOf("-b", "$sysdataDir/sys_empty:/sys/fs/selinux")
        for (entry in entries) {
            args += "-b"
            args += "$sysdataDir/${entry.name}:${entry.guestPath}"
        }
        return args
    }

    private class Entry(val name: String, val guestPath: String, val content: (List<Int>) -> String)

    private val entries = listOf(
        Entry("loadavg", "/proc/loadavg") { LOADAVG },
        Entry("stat", "/proc/stat") { cpus -> stat(cpus) },
        Entry("uptime", "/proc/uptime") { cpus -> uptime(cpus) },
        Entry("version", "/proc/version") { VERSION },
        Entry("vmstat", "/proc/vmstat") { VMSTAT },
        Entry("sysctl_entry_cap_last_cap", "/proc/sys/kernel/cap_last_cap") { "40\n" },
        Entry("sysctl_inotify_max_user_watches", "/proc/sys/fs/inotify/max_user_watches") { "4096\n" },
        Entry("sysctl_kernel_overflowuid", "/proc/sys/kernel/overflowuid") { OVERFLOW_ID },
        Entry("sysctl_kernel_overflowgid", "/proc/sys/kernel/overflowgid") { OVERFLOW_ID },
    )

    private const val LOADAVG = "0.08 0.04 0.01 1/234 891\n"
    private const val OVERFLOW_ID = "65534\n"
    private const val UPTIME_SECONDS = "124.08"

    private val VERSION = "Linux version $FAKE_KERNEL_RELEASE (zerotermux@localhost) " +
        "(gcc (GCC) 13.3.0, GNU ld (GNU Binutils) 2.42) $FAKE_KERNEL_VERSION\n"

    // One plausible counter row per CPU (user nice system idle iowait irq
    // softirq steal guest guest_nice, in USER_HZ ticks), cycled over the host's
    // CPU count. The idle column feeds /proc/uptime's second field.
    private val cpuRows = listOf(
        intArrayOf(38, 0, 287, 11904, 76, 9, 4, 10, 0, 0),
        intArrayOf(52, 0, 643, 11138, 28, 251, 229, 14, 0, 0),
        intArrayOf(471, 0, 512, 11347, 31, 11, 3, 9, 0, 0),
        intArrayOf(344, 0, 218, 11791, 19, 24, 6, 8, 0, 0),
        intArrayOf(281, 0, 255, 11841, 14, 10, 2, 11, 0, 0),
        intArrayOf(263, 0, 244, 11907, 17, 4, 1, 9, 0, 0),
        intArrayOf(418, 0, 498, 11452, 26, 7, 1, 10, 0, 0),
        intArrayOf(29, 0, 165, 12176, 44, 9, 1, 12, 0, 0),
    )
    private const val IDLE_COLUMN = 3
    private const val USER_HZ = 100

    private val STAT_TAIL = "intr 894512 34 201 0 0 0 0 3 0 1 0 0 18234 19007 0 4102 193 0 0 0\n" +
        "ctxt 132087\n" +
        "btime 1764432000\n" +
        "processes 688\n" +
        "procs_running 1\n" +
        "procs_blocked 0\n" +
        "softirq 51204 0 4311 4 18022 9031 0 171 8840 0 15211\n"

    private fun stat(cpus: List<Int>): String {
        val rows = cpus.mapIndexed { index, cpu -> cpu to cpuRows[index % cpuRows.size] }
        val totals = IntArray(10) { column -> rows.sumOf { it.second[column] } }
        return buildString {
            append("cpu  ").append(totals.joinToString(" ")).append('\n')
            for ((cpu, row) in rows) {
                append("cpu").append(cpu).append(' ').append(row.joinToString(" ")).append('\n')
            }
            append(STAT_TAIL)
        }
    }

    private fun uptime(cpus: List<Int>): String {
        val idleTicks = cpus.mapIndexed { index, _ -> cpuRows[index % cpuRows.size][IDLE_COLUMN] }.sum()
        val idle = idleTicks / USER_HZ
        val fraction = (idleTicks % USER_HZ).toString().padStart(2, '0')
        return "$UPTIME_SECONDS $idle.$fraction\n"
    }

    // Kernel counter names with plausible values; readers look fields up by
    // name, so the set mirrors what common tools (free, vmstat, htop) ask for.
    private val VMSTAT = """
        nr_free_pages 1607421
        nr_zone_inactive_anon 201344
        nr_zone_active_anon 9102
        nr_zone_inactive_file 24617
        nr_zone_active_file 47885
        nr_zone_unevictable 511
        nr_zone_write_pending 0
        nr_mlock 0
        nr_bounce 0
        nr_zspages 0
        nr_free_cma 0
        numa_hit 1102844
        numa_miss 0
        numa_foreign 0
        numa_interleave 640
        numa_local 1102844
        numa_other 0
        nr_inactive_anon 201344
        nr_active_anon 9102
        nr_inactive_file 24617
        nr_active_file 47885
        nr_unevictable 511
        nr_slab_reclaimable 7644
        nr_slab_unreclaimable 8120
        nr_isolated_anon 0
        nr_isolated_file 0
        workingset_nodes 0
        workingset_refault_anon 0
        workingset_refault_file 0
        workingset_activate_anon 0
        workingset_activate_file 0
        workingset_restore_anon 0
        workingset_restore_file 0
        workingset_nodereclaim 0
        nr_anon_pages 6812
        nr_mapped 9430
        nr_file_pages 262104
        nr_dirty 0
        nr_writeback 0
        nr_writeback_temp 0
        nr_shmem 165002
        nr_shmem_hugepages 0
        nr_shmem_pmdmapped 0
        nr_file_hugepages 0
        nr_file_pmdmapped 0
        nr_anon_transparent_hugepages 0
        nr_vmscan_write 0
        nr_vmscan_immediate_reclaim 0
        nr_dirtied 0
        nr_written 0
        nr_throttled_written 0
        nr_kernel_misc_reclaimable 0
        nr_foll_pin_acquired 0
        nr_foll_pin_released 0
        nr_kernel_stack 2915
        nr_page_table_pages 402
        nr_sec_page_table_pages 0
        nr_swapcached 0
        pgpromote_success 0
        pgpromote_candidate 0
        nr_dirty_threshold 412880
        nr_dirty_background_threshold 206440
        pgpgin 912440
        pgpgout 0
        pswpin 0
        pswpout 0
        pgalloc_dma 190
        pgalloc_dma32 244
        pgalloc_normal 1290331
        pgalloc_movable 0
        pgalloc_device 0
        allocstall_dma 0
        allocstall_dma32 0
        allocstall_normal 0
        allocstall_movable 0
        allocstall_device 0
        pgskip_dma 0
        pgskip_dma32 0
        pgskip_normal 0
        pgskip_movable 0
        pgskip_device 0
        pgfree 2988776
        pgactivate 0
        pgdeactivate 0
        pglazyfree 0
        pgfault 201455
        pgmajfault 377
        pglazyfreed 0
        pgrefill 0
        pgreuse 20518
        pgsteal_kswapd 0
        pgsteal_direct 0
        pgsteal_khugepaged 0
        pgdemote_kswapd 0
        pgdemote_direct 0
        pgdemote_khugepaged 0
        pgscan_kswapd 0
        pgscan_direct 0
        pgscan_khugepaged 0
        pgscan_direct_throttle 0
        pgscan_anon 0
        pgscan_file 0
        pgsteal_anon 0
        pgsteal_file 0
        zone_reclaim_failed 0
        pginodesteal 0
        slabs_scanned 0
        kswapd_inodesteal 0
        kswapd_low_wmark_hit_quickly 0
        kswapd_high_wmark_hit_quickly 0
        pageoutrun 0
        pgrotated 0
        drop_pagecache 0
        drop_slab 0
        oom_kill 0
        numa_pte_updates 0
        numa_huge_pte_updates 0
        numa_hint_faults 0
        numa_hint_faults_local 0
        numa_pages_migrated 0
        pgmigrate_success 0
        pgmigrate_fail 0
        thp_migration_success 0
        thp_migration_fail 0
        thp_migration_split 0
        compact_migrate_scanned 0
        compact_free_scanned 0
        compact_isolated 0
        compact_stall 0
        compact_fail 0
        compact_success 0
        compact_daemon_wake 0
        compact_daemon_migrate_scanned 0
        compact_daemon_free_scanned 0
        htlb_buddy_alloc_success 0
        htlb_buddy_alloc_fail 0
        cma_alloc_success 0
        cma_alloc_fail 0
        unevictable_pgs_culled 24410
        unevictable_pgs_scanned 0
        unevictable_pgs_rescued 612
        unevictable_pgs_mlocked 612
        unevictable_pgs_munlocked 612
        unevictable_pgs_cleared 0
        unevictable_pgs_stranded 0
        thp_fault_alloc 9
        thp_fault_fallback 0
        thp_fault_fallback_charge 0
        thp_collapse_alloc 2
        thp_collapse_alloc_failed 0
        thp_file_alloc 0
        thp_file_fallback 0
        thp_file_fallback_charge 0
        thp_file_mapped 0
        thp_split_page 0
        thp_split_page_failed 0
        thp_deferred_split_page 0
        thp_split_pmd 1
        thp_scan_exceed_none_pte 0
        thp_scan_exceed_swap_pte 0
        thp_scan_exceed_share_pte 0
        thp_split_pud 0
        thp_zero_page_alloc 0
        thp_zero_page_alloc_failed 0
        thp_swpout 0
        thp_swpout_fallback 0
        balloon_inflate 0
        balloon_deflate 0
        balloon_migrate 0
        swap_ra 0
        swap_ra_hit 0
        ksm_swpin_copy 0
        cow_ksm 0
        zswpin 0
        zswpout 0
        direct_map_level2_splits 31
        direct_map_level3_splits 0
        nr_unstable 0
    """.trimIndent() + "\n"
}
