package com.will.ambienthome.model

import java.util.Locale
import java.util.Random

/**
 * Independent first-principles property & boundary test suite for:
 * AppOrdering, Models, CustomShortcuts, and BootAutoLaunch.
 * Standalone JVM runner executed automatically by launcher/build.ps1.
 */
object HomeLogicTest {

    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
        } else {
            failed++
            System.err.println("  FAIL [$name]${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
    }

    private fun <T> checkEq(name: String, expected: T, actual: T) {
        check(name, expected == actual, "expected=$expected actual=$actual")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testAppOrderingRandomizedReferenceOracle()
        testAppOrderingUnicodeDuplicatesAndTieBreaking()
        testAppOrderingMoveBoundsAndShiftPropertyOracle()
        testAppOrderingAdversarialBoundsAndUnsortedInputs()
        testCustomShortcutsMacAndMagicPacketOracle()
        testCustomShortcutsBroadcastAndSubnetIpOracle()
        testBootAutoLaunchStateMachineAndOverflow()
        testModelsEnumsAndRoundTrips()
        testWallpaperSourceNextIndexExhaustiveOracle()
        testWallpaperSourceComputeSampleSizeOracle()
        testSystemStatusSignalBarsVisualKeyAndCleanSsid()
        testAppearanceAndAppEntryInvariants()
        testDiagnosticsHardwareLineExhaustive()
        testTurkishLocaleDeterminismSuite()
        testAppOrderingDuplicateVisibleAndExtremeIntSuite()
        testCustomShortcutsSpecialIpv4AndExhaustiveCtlSuite()
        testAdversarialStatusDiagnosticsAndBootBanner()

        println("HomeLogicTest: passed=$passed failed=$failed")
        if (failed > 0) {
            System.exit(1)
        }
    }

    /**
     * Independent declarative reference oracle for AppOrdering.orderPackageNames.
     * Computes a pure total-order rank tuple for every distinct visible package
     * instead of mirroring imperative multi-pass list building.
     */
    private fun referenceOrderPackageNames(
        installed: List<Pair<String, String>>,
        hidden: Set<String>,
        pinned: List<String>,
        dockOrder: List<String>,
        defaultPriority: List<String>
    ): List<String> {
        val firstLabel = HashMap<String, String>()
        for ((pkg, label) in installed) {
            if (pkg !in hidden && !firstLabel.containsKey(pkg)) {
                firstLabel[pkg] = label
            }
        }
        val pinRank = HashMap<String, Int>()
        for (p in pinned) if (!pinRank.containsKey(p)) pinRank[p] = pinRank.size
        val dockRank = HashMap<String, Int>()
        for (p in dockOrder) if (!dockRank.containsKey(p)) dockRank[p] = dockRank.size
        val defRank = HashMap<String, Int>()
        for (p in defaultPriority) if (!defRank.containsKey(p)) defRank[p] = defRank.size

        fun rankOf(pkg: String): Pair<Int, Int> {
            pinRank[pkg]?.let { return 0 to it }
            dockRank[pkg]?.let { return 1 to it }
            defRank[pkg]?.let { return 2 to it }
            return 3 to 0
        }

        return firstLabel.keys.sortedWith { a, b ->
            val ra = rankOf(a)
            val rb = rankOf(b)
            if (ra.first != rb.first) return@sortedWith ra.first.compareTo(rb.first)
            if (ra.first < 3) return@sortedWith ra.second.compareTo(rb.second)
            val la = firstLabel.getValue(a).lowercase(Locale.ROOT)
            val lb = firstLabel.getValue(b).lowercase(Locale.ROOT)
            val cmp = la.compareTo(lb)
            if (cmp != 0) cmp else a.compareTo(b)
        }
    }

    private fun testAppOrderingRandomizedReferenceOracle() {
        val rng = Random(0xA990_2026L)
        val labelPool = arrayOf(
            "Alpha", "alpha", "BETA", "Zebra", "Кинопоиск", "кинопоиск", "Ёлка", "Яндекс",
            "SmartTube", "Nova Video", "🎬 Movies", "🔥 Stream", "123 App", "  Spaced ", "",
            "I-App", "i-app", "İzmir", "Ωmega", "αβγ", "SameLabel", "SameLabel"
        )
        val forcedSizes = intArrayOf(0, 1, 2, 3, 5, 12, 18, 48, 96, 120)
        var allOracleMatch = true
        var allBijectionOk = true
        var allHiddenExcluded = true
        var allPartitionStrict = true
        var allIdempotent = true
        var allGhostStable = true
        var failureDetail = ""

        for (trial in 0 until 600) {
            val baseSize = if (trial < forcedSizes.size) forcedSizes[trial] else rng.nextInt(121)
            val installed = ArrayList<Pair<String, String>>(baseSize + 10)
            val pkgUniverse = ArrayList<String>(baseSize + 15)
            for (i in 0 until baseSize) {
                val pkg = "com.app.t$trial.n${rng.nextInt(maxOf(1, baseSize * 2))}_$i"
                pkgUniverse.add(pkg)
                installed.add(pkg to labelPool[rng.nextInt(labelPool.size)])
            }
            // Inject duplicate installed entries with conflicting labels (first seen must win)
            val dupCount = if (baseSize == 0) 0 else rng.nextInt(minOf(6, baseSize) + 1)
            repeat(dupCount) {
                val existing = pkgUniverse[rng.nextInt(pkgUniverse.size)]
                installed.add(existing to "CONFLICT_${rng.nextInt(99)}")
            }
            // Inject ghost / uninstalled packages into ordering lists
            val ghosts = List(rng.nextInt(6)) { "com.ghost.u${trial}_$it" }
            val candidates = pkgUniverse + ghosts

            fun sampleList(maxLen: Int): List<String> {
                if (candidates.isEmpty() || maxLen <= 0) return emptyList()
                val n = rng.nextInt(maxLen + 1)
                return List(n) { candidates[rng.nextInt(candidates.size)] }
            }

            val hidden = sampleList(minOf(25, candidates.size)).toSet()
            val pinned = sampleList(minOf(20, candidates.size))
            val dockOrder = sampleList(minOf(40, candidates.size))
            val defaultPriority = sampleList(minOf(15, candidates.size))

            val actual = AppOrdering.orderPackageNames(installed, hidden, pinned, dockOrder, defaultPriority)
            val expected = referenceOrderPackageNames(installed, hidden, pinned, dockOrder, defaultPriority)

            if (actual != expected && allOracleMatch) {
                allOracleMatch = false
                failureDetail = "trial=$trial expected=$expected actual=$actual"
            }

            val distinctVisible = installed.map { it.first }.filter { it !in hidden }.toSet()
            if (actual.size != distinctVisible.size || actual.toSet() != distinctVisible) {
                allBijectionOk = false
            }
            if (actual.any { it in hidden }) {
                allHiddenExcluded = false
            }

            val expectedPinnedPrefix = pinned.filter { it in distinctVisible }.distinct()
            val pinnedSet = pinned.toSet()
            if (actual.take(expectedPinnedPrefix.size) != expectedPinnedPrefix ||
                actual.drop(expectedPinnedPrefix.size).any { it in pinnedSet }
            ) {
                allPartitionStrict = false
            }

            // Idempotency: re-ordering with dockOrder=actual must reproduce exact same order
            val secondPass = AppOrdering.orderPackageNames(installed, hidden, pinned, actual, defaultPriority)
            val secondNoDefault = AppOrdering.orderPackageNames(installed, hidden, pinned, actual, emptyList())
            if (secondPass != actual || secondNoDefault != actual) {
                allIdempotent = false
            }

            // Ghost invariance: adding uninstalled packages everywhere cannot change visible output
            val ghostExtra = listOf("com.never.installed.1", "com.never.installed.2")
            val withGhosts = AppOrdering.orderPackageNames(
                installed = installed,
                hidden = hidden + "com.never.installed.3",
                pinned = ghostExtra + pinned + ghostExtra,
                dockOrder = ghostExtra + dockOrder,
                defaultPriority = defaultPriority + ghostExtra
            )
            if (withGhosts != actual) {
                allGhostStable = false
            }
        }

        check("AppOrdering 600 randomized catalogs match independent oracle", allOracleMatch, failureDetail)
        check("AppOrdering 600 catalogs satisfy bijection/no-duplicates invariant", allBijectionOk)
        check("AppOrdering 600 catalogs exclude all hidden packages", allHiddenExcluded)
        check("AppOrdering 600 catalogs strictly partition pinned prefix before unpinned", allPartitionStrict)
        check("AppOrdering 600 catalogs are strictly idempotent", allIdempotent)
        check("AppOrdering 600 catalogs are invariant under uninstalled ghost entries", allGhostStable)
    }

    private fun testAppOrderingUnicodeDuplicatesAndTieBreaking() {
        val installed = listOf(
            "com.z" to "Кино",
            "com.a" to "кино",
            "com.m" to "Кино",
            "com.a" to "ААА_DuplicateShouldBeIgnored",
            "com.emoji1" to "🎬 Beta",
            "com.emoji2" to "🎬 alpha",
            "com.hidden" to "AAA"
        )
        val ordered = AppOrdering.orderPackageNames(
            installed = installed,
            hidden = setOf("com.hidden"),
            pinned = listOf("com.z", "com.z", "com.missing"),
            dockOrder = listOf("com.z", "com.emoji1", "com.emoji1"),
            defaultPriority = listOf("com.emoji2")
        )
        checkEq(
            "deterministic dedupe, first-label retention, Cyrillic tie-break by pkg",
            listOf("com.z", "com.emoji1", "com.emoji2", "com.a", "com.m"),
            ordered
        )

        // All packages hidden -> empty result
        val allHidden = AppOrdering.orderPackageNames(
            installed = installed,
            hidden = installed.map { it.first }.toSet(),
            pinned = listOf("com.z"),
            dockOrder = listOf("com.a"),
            defaultPriority = listOf("com.m")
        )
        checkEq("all hidden returns empty list", emptyList(), allHidden)

        // Empty installed -> empty result
        checkEq(
            "empty installed returns empty list",
            emptyList(),
            AppOrdering.orderPackageNames(emptyList(), emptySet(), listOf("a"), listOf("b"), listOf("c"))
        )
    }

    private fun testAppOrderingMoveBoundsAndShiftPropertyOracle() {
        val rng = Random(0x51F7_2026L)
        var boundsMatchShift = true
        var boundaryWallHeld = true
        var exactSwapAndRoundTrip = true
        var offscreenPinnedPreserved = true
        var multiStepSafe = true
        var detail = ""

        for (trial in 0 until 200) {
            val size = if (trial < 5) trial else rng.nextInt(25)
            val pinnedCount = if (size == 0) 0 else rng.nextInt(size + 1)
            val visible = List(size) { i -> if (i < pinnedCount) "p_$i" else "u_${i - pinnedCount}" }
            val offscreen = List(rng.nextInt(4)) { "p_off_$it" }
            val allPinned = visible.take(pinnedCount) + offscreen

            for (i in 0 until size) {
                val pkg = visible[i]
                val isPinned = i < pinnedCount
                val bounds = AppOrdering.computeMoveBounds(i, size, pinnedCount, isPinned)
                val leftRes = AppOrdering.shiftPackageOrder(visible, allPinned, pkg, -1)
                val rightRes = AppOrdering.shiftPackageOrder(visible, allPinned, pkg, +1)

                if (bounds.canMoveLeft != (leftRes != null) || bounds.canMoveRight != (rightRes != null)) {
                    boundsMatchShift = false
                    detail = "trial=$trial i=$i size=$size pinnedCount=$pinnedCount bounds=$bounds left=${leftRes != null} right=${rightRes != null}"
                }

                // Boundary wall: last pinned never moves right; first unpinned never moves left
                if (isPinned && i == pinnedCount - 1 && (bounds.canMoveRight || rightRes != null)) {
                    boundaryWallHeld = false
                }
                if (!isPinned && i == pinnedCount && (bounds.canMoveLeft || leftRes != null)) {
                    boundaryWallHeld = false
                }

                // Exact swap + round-trip check for +1 and -1
                for ((delta, res) in listOf(-1 to leftRes, +1 to rightRes)) {
                    if (res == null) continue
                    val target = i + delta
                    val expectedDock = visible.toMutableList().apply {
                        val moved = removeAt(i)
                        add(target, moved)
                    }
                    if (res.newDockOrder != expectedDock) {
                        exactSwapAndRoundTrip = false
                    }
                    if (isPinned) {
                        val expectedPin = expectedDock.take(pinnedCount) + offscreen
                        if (res.newPinnedOrder != expectedPin) {
                            offscreenPinnedPreserved = false
                        }
                        val back = AppOrdering.shiftPackageOrder(res.newDockOrder, res.newPinnedOrder!!, pkg, -delta)
                        if (back == null || back.newDockOrder != visible || back.newPinnedOrder != allPinned) {
                            exactSwapAndRoundTrip = false
                        }
                    } else {
                        if (res.newPinnedOrder != null) {
                            offscreenPinnedPreserved = false
                        }
                        val back = AppOrdering.shiftPackageOrder(res.newDockOrder, allPinned, pkg, -delta)
                        if (back == null || back.newDockOrder != visible || back.newPinnedOrder != null) {
                            exactSwapAndRoundTrip = false
                        }
                    }
                }
            }

            // Multi-step & extreme deltas must never cross partition or throw
            if (size > 0) {
                val pick = rng.nextInt(size)
                val pkg = visible[pick]
                val isPinned = pick < pinnedCount
                val zoneStart = if (isPinned) 0 else pinnedCount
                val zoneEnd = if (isPinned) pinnedCount - 1 else size - 1
                for (delta in intArrayOf(0, -2, +2, -5, +5, Int.MIN_VALUE, Int.MAX_VALUE)) {
                    val res = AppOrdering.shiftPackageOrder(visible, allPinned, pkg, delta)
                    val targetLong = pick.toLong() + delta.toLong()
                    val shouldSucceed = delta != 0 && targetLong in zoneStart.toLong()..zoneEnd.toLong()
                    if ((res != null) != shouldSucceed) {
                        multiStepSafe = false
                    }
                    if (res != null) {
                        val pSet = allPinned.toSet()
                        if (res.newDockOrder.size != size ||
                            res.newDockOrder.take(pinnedCount).any { it !in pSet } ||
                            res.newDockOrder.drop(pinnedCount).any { it in pSet }
                        ) {
                            multiStepSafe = false
                        }
                    }
                }
            }
        }

        check("computeMoveBounds matches shiftPackageOrder availability across 200 catalogs", boundsMatchShift, detail)
        check("pinned/unpinned partition wall never crossed", boundaryWallHeld)
        check("shiftPackageOrder exact transposition & left<->right round-trip", exactSwapAndRoundTrip)
        check("shiftPackageOrder preserves offscreen pinned order & leaves unpinned null", offscreenPinnedPreserved)
        check("shiftPackageOrder multi-step & extreme deltas respect zone bounds", multiStepSafe)
    }

    private fun testAppOrderingAdversarialBoundsAndUnsortedInputs() {
        // Out-of-bounds indices & non-positive sizes
        checkEq("negative index returns false/false", AppOrdering.MoveBounds(false, false), AppOrdering.computeMoveBounds(-1, 4, 2, true))
        checkEq("index == visibleSize returns false/false", AppOrdering.MoveBounds(false, false), AppOrdering.computeMoveBounds(4, 4, 2, false))
        checkEq("visibleSize == 0 returns false/false", AppOrdering.MoveBounds(false, false), AppOrdering.computeMoveBounds(0, 0, 0, false))
        checkEq("negative visibleSize returns false/false", AppOrdering.MoveBounds(false, false), AppOrdering.computeMoveBounds(0, -3, 0, false))

        // Unclamped pinnedCount MUST NOT report impossible out-of-bounds moves
        checkEq(
            "pinnedCount < 0 at index 0 MUST NOT allow canMoveLeft",
            AppOrdering.MoveBounds(false, true),
            AppOrdering.computeMoveBounds(index = 0, visibleSize = 4, pinnedCount = -1, isPinned = false)
        )
        checkEq(
            "pinnedCount > visibleSize at last index MUST NOT allow canMoveRight",
            AppOrdering.MoveBounds(true, false),
            AppOrdering.computeMoveBounds(index = 3, visibleSize = 4, pinnedCount = 10, isPinned = true)
        )

        // Zone mismatch: isPinned=true at index >= pinnedCount (or isPinned=false at index < pinnedCount) MUST be disabled
        checkEq(
            "isPinned=true outside pinned prefix returns false/false",
            AppOrdering.MoveBounds(false, false),
            AppOrdering.computeMoveBounds(index = 3, visibleSize = 4, pinnedCount = 2, isPinned = true)
        )
        checkEq(
            "isPinned=false inside pinned prefix returns false/false",
            AppOrdering.MoveBounds(false, false),
            AppOrdering.computeMoveBounds(index = 0, visibleSize = 4, pinnedCount = 2, isPinned = false)
        )

        // Unsorted / interleaved visiblePkgs MUST NOT corrupt pinned partition or promote unpinned apps
        checkEq(
            "unsorted [u1, p1] shifting p1 left returns null",
            null,
            AppOrdering.shiftPackageOrder(listOf("u1", "p1"), listOf("p1"), "p1", -1)
        )
        checkEq(
            "interleaved [p1, u1, p2] shifting p1 right MUST return null (never promote u1 into pinned)",
            null,
            AppOrdering.shiftPackageOrder(listOf("p1", "u1", "p2"), listOf("p1", "p2"), "p1", +1)
        )
        checkEq(
            "interleaved [u1, p1, u2] shifting u2 left MUST return null (never swap across pinned p1)",
            null,
            AppOrdering.shiftPackageOrder(listOf("u1", "p1", "u2"), listOf("p1"), "u2", -1)
        )

        // Duplicate entries in allPinned must be deduplicated in newPinnedOrder
        val deduped = AppOrdering.shiftPackageOrder(
            visiblePkgs = listOf("p1", "p2", "u1"),
            allPinned = listOf("p1", "p2", "p_off", "p_off", "p1"),
            pkg = "p2",
            delta = -1
        )
        checkEq("duplicate allPinned deduplicated in newPinnedOrder", listOf("p2", "p1", "p_off"), deduped?.newPinnedOrder)

        // Missing package & zero delta
        checkEq("unknown package returns null", null, AppOrdering.shiftPackageOrder(listOf("p1", "u1"), listOf("p1"), "missing", +1))
        checkEq("zero delta returns null", null, AppOrdering.shiftPackageOrder(listOf("p1", "p2"), listOf("p1", "p2"), "p1", 0))
    }

    private fun testCustomShortcutsMacAndMagicPacketOracle() {
        // Valid forms
        checkEq("colon lower normalized", "AA:BB:CC:DD:EE:FF", CustomShortcuts.normalizeMac("aa:bb:cc:dd:ee:ff"))
        checkEq("dash mixed normalized", "01:23:45:67:89:AB", CustomShortcuts.normalizeMac("01-23-45-67-89-aB"))
        checkEq("bare 12-hex normalized", "DE:AD:BE:EF:12:34", CustomShortcuts.normalizeMac("deadbeef1234"))
        checkEq("ASCII space-padded MAC normalized", "10:20:30:40:50:60", CustomShortcuts.normalizeMac("  10:20:30:40:50:60  "))

        // Invalid & adversarial MAC inputs
        val badMacs = listOf(
            "",
            "   ",
            "00:00:00:00:00:00",
            "00-00-00-00-00-00",
            "000000000000",
            "FF:FF:FF:FF:FF:FF",
            "ff-ff-ff-ff-ff-ff",
            "ffffffffffff",
            "aa:bb-cc:dd:ee:ff",
            "aa-bb:cc:dd:ee:ff",
            "aabb.ccdd.eeff",
            "AA:BB:CC:DD:EE",
            "AA:BB:CC:DD:EE:FF:00",
            "AA:BB:CC:DD:EE:FF:",
            ":AA:BB:CC:DD:EE:FF",
            "AA:B:CC:DD:EE:FF",
            "GG:BB:CC:DD:EE:FF",
            "AA:BB:CC:DD:EE:F\u0000",
            "\t10:20:30:40:50:60\n",
            "10:20:30:40:50:60\r\n",
            "AA:BB:CC:DD:EE:FF;id",
            "intent://wol#Intent;end",
            "$(reboot)",
            "AA:BB:CC:DD:EE: FF",
            "١٢:٣٤:٥٦:٧٨:٩٠:AB"
        )
        for (bad in badMacs) {
            checkEq("reject bad MAC '$bad'", null, CustomShortcuts.normalizeMac(bad))
            checkEq("isValidMac false for '$bad'", false, CustomShortcuts.isValidMac(bad))
            checkEq("buildMagicPacket null for '$bad'", null, CustomShortcuts.buildMagicPacket(bad))
        }

        // Randomized 100 valid MACs: verify exact 102-byte Magic Packet oracle (6x0xFF + 16xMAC)
        val rng = Random(0xB01_2026L)
        var allPacketsOk = true
        for (i in 0 until 100) {
            val bytes = ByteArray(6)
            rng.nextBytes(bytes)
            if (bytes.all { it == 0.toByte() } || bytes.all { it == 0xFF.toByte() }) {
                bytes[0] = 0x12
            }
            val sep = when (i % 3) {
                0 -> ":"
                1 -> "-"
                else -> ""
            }
            val raw = bytes.joinToString(sep) { b ->
                val hex = (b.toInt() and 0xFF).toString(16).padStart(2, '0')
                if (i % 2 == 0) hex.lowercase(Locale.ROOT) else hex.uppercase(Locale.ROOT)
            }
            val norm = CustomShortcuts.normalizeMac(raw)
            val expectedNorm = bytes.joinToString(":") { b ->
                (b.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase(Locale.ROOT)
            }
            val pkt = CustomShortcuts.buildMagicPacket(raw)
            if (norm != expectedNorm || pkt == null || pkt.size != 102) {
                allPacketsOk = false
                break
            }
            for (h in 0 until 6) if (pkt[h] != 0xFF.toByte()) allPacketsOk = false
            for (rep in 0 until 16) {
                for (k in 0 until 6) {
                    if (pkt[6 + rep * 6 + k] != bytes[k]) allPacketsOk = false
                }
            }
        }
        check("100 randomized MACs produce exact 102-byte Magic Packets", allPacketsOk)

        // isWolShortcut exact-match security checks
        checkEq("isWolShortcut exact match", true, CustomShortcuts.isWolShortcut(CustomShortcuts.WOL_PACKAGE))
        checkEq("isWolShortcut rejects suffix", false, CustomShortcuts.isWolShortcut(CustomShortcuts.WOL_PACKAGE + ".evil"))
        checkEq("isWolShortcut rejects whitespace", false, CustomShortcuts.isWolShortcut(" ${CustomShortcuts.WOL_PACKAGE} "))
        checkEq("isWolShortcut rejects uppercase", false, CustomShortcuts.isWolShortcut(CustomShortcuts.WOL_PACKAGE.uppercase(Locale.ROOT)))
        checkEq("isWolShortcut rejects intent URI", false, CustomShortcuts.isWolShortcut("intent://${CustomShortcuts.WOL_PACKAGE}"))
    }

    private fun testCustomShortcutsBroadcastAndSubnetIpOracle() {
        // Valid broadcast IPs
        checkEq("valid LAN broadcast kept", "192.168.1.255", CustomShortcuts.normalizeBroadcastIp("192.168.1.255"))
        checkEq("trimmed valid broadcast kept", "10.0.0.255", CustomShortcuts.normalizeBroadcastIp("  10.0.0.255  "))
        checkEq("global broadcast kept", "255.255.255.255", CustomShortcuts.normalizeBroadcastIp("255.255.255.255"))
        checkEq("boundary 1.0.0.255 kept", "1.0.0.255", CustomShortcuts.normalizeBroadcastIp("1.0.0.255"))

        // Strict RFC 3986 IPv4 rejection on normalizeBroadcastIp (must fall back to 255.255.255.255)
        val badBroadcasts = listOf(
            "",
            "   ",
            "0.0.0.0",
            "+1.2.3.4",
            "+19.+16.+1.+25",
            "-0.-0.-0.-0",
            "-1.168.1.255",
            "192.168.01.255",
            "010.0.0.255",
            "192.168.00.255",
            "000192.168.1.255",
            "192.168.300.1",
            "192.168.1.256",
            "192.168.1",
            "192.168.1.1.1",
            "192.168.1.",
            ".192.168.1.255",
            "192.168.1.255\u0000",
            "192.168.1.255;reboot",
            "http://192.168.1.255",
            "١٩٢.١٦٨.١.٢٥٥",
            "not-an-ip"
        )
        for (bad in badBroadcasts) {
            checkEq(
                "normalizeBroadcastIp rejects '$bad' -> default",
                WolTarget.DEFAULT_BROADCAST,
                CustomShortcuts.normalizeBroadcastIp(bad)
            )
        }

        // Valid subnet derivations
        checkEq("derive /24 from host .1", "192.0.2.255", CustomShortcuts.deriveSubnetBroadcast("192.0.2.1"))
        checkEq("derive /24 from host .254", "10.20.30.255", CustomShortcuts.deriveSubnetBroadcast(" 10.20.30.254 "))
        checkEq("derive /24 from 0-middle octet", "172.16.0.42".let { "172.16.0.255" }, CustomShortcuts.deriveSubnetBroadcast("172.16.0.42"))

        // Adversarial rejections on deriveSubnetBroadcast
        val badLocalIps = listOf(
            "",
            "192.168.1.0",
            "192.168.1.255",
            "0.0.0.0",
            "+10.0.0.1",
            "-0.0.0.1",
            "192.168.01.10",
            "000192.168.1.10",
            "192.168.1.01",
            "192.168.1.256",
            "256.1.1.1",
            "192.168.1",
            "192.168.1.1.1",
            "١٩٢.١٦٨.١.١٠",
            "192.168.1.10\u0000",
            "intent://192.168.1.10"
        )
        for (bad in badLocalIps) {
            checkEq("deriveSubnetBroadcast rejects '$bad'", null, CustomShortcuts.deriveSubnetBroadcast(bad))
        }
    }

    private fun testBootAutoLaunchStateMachineAndOverflow() {
        val base = BootAutoLaunchConfig(enabled = true, packageName = "org.smarttube.stable", lastHandledBootId = "boot-1")
        checkEq("disabled never triggers", false, BootAutoLaunch.shouldTrigger("boot-2", base.copy(enabled = false)))
        checkEq("empty pkg never triggers", false, BootAutoLaunch.shouldTrigger("boot-2", base.copy(packageName = "")))
        checkEq("blank pkg never triggers", false, BootAutoLaunch.shouldTrigger("boot-2", base.copy(packageName = " \t\n ")))
        checkEq("empty bootId never triggers", false, BootAutoLaunch.shouldTrigger("", base))
        checkEq("blank bootId never triggers", false, BootAutoLaunch.shouldTrigger("  \r\n ", base))
        checkEq("exact same bootId skipped", false, BootAutoLaunch.shouldTrigger("boot-1", base))
        checkEq("whitespace-padded same bootId skipped", false, BootAutoLaunch.shouldTrigger("  boot-1\n", base.copy(lastHandledBootId = "\tboot-1 ")))
        checkEq("different bootId triggers", true, BootAutoLaunch.shouldTrigger("boot-2", base))
        checkEq("case-sensitive UUID change triggers", true, BootAutoLaunch.shouldTrigger("BOOT-1", base))

        // Exhaustive countdownRemainingSec boundary table
        checkEq("elapsed negative clamped to total", 3, BootAutoLaunch.countdownRemainingSec(-1L))
        checkEq("elapsed Long.MIN_VALUE clamped to total", 3, BootAutoLaunch.countdownRemainingSec(Long.MIN_VALUE))
        checkEq("elapsed 0ms -> 3s", 3, BootAutoLaunch.countdownRemainingSec(0L))
        checkEq("elapsed 999ms -> 3s", 3, BootAutoLaunch.countdownRemainingSec(999L))
        checkEq("elapsed 1000ms -> 2s", 2, BootAutoLaunch.countdownRemainingSec(1000L))
        checkEq("elapsed 1999ms -> 2s", 2, BootAutoLaunch.countdownRemainingSec(1999L))
        checkEq("elapsed 2000ms -> 1s", 1, BootAutoLaunch.countdownRemainingSec(2000L))
        checkEq("elapsed 2999ms -> 1s", 1, BootAutoLaunch.countdownRemainingSec(2999L))
        checkEq("elapsed 3000ms -> 0s", 0, BootAutoLaunch.countdownRemainingSec(3000L))
        checkEq("totalSec=0 -> 0", 0, BootAutoLaunch.countdownRemainingSec(0L, totalSec = 0))
        checkEq("totalSec=-5 -> 0", 0, BootAutoLaunch.countdownRemainingSec(0L, totalSec = -5))

        // 64-bit elapsedMs MUST NOT overflow 32-bit Int truncation!
        checkEq("elapsed (Int.MAX+1)*1000ms -> 0 (no Int overflow)", 0, BootAutoLaunch.countdownRemainingSec((Int.MAX_VALUE.toLong() + 1L) * 1000L))
        checkEq("elapsed 3e12 ms -> 0 (no Int overflow)", 0, BootAutoLaunch.countdownRemainingSec(3_000_000_000_000L))
        checkEq("elapsed 2^32*1000 ms -> 0 (no Int wrap to 0)", 0, BootAutoLaunch.countdownRemainingSec(4_294_967_296_000L))
        checkEq("elapsed Long.MAX_VALUE -> 0 (no Int overflow)", 0, BootAutoLaunch.countdownRemainingSec(Long.MAX_VALUE))

        // Wi-Fi timeout exact boundaries
        checkEq("wifi wait -1ms false", false, BootAutoLaunch.isWifiWaitTimedOut(-1L))
        checkEq("wifi wait Long.MIN_VALUE false", false, BootAutoLaunch.isWifiWaitTimedOut(Long.MIN_VALUE))
        checkEq("wifi wait 24999ms false", false, BootAutoLaunch.isWifiWaitTimedOut(24_999L))
        checkEq("wifi wait 25000ms true", true, BootAutoLaunch.isWifiWaitTimedOut(25_000L))
        checkEq("wifi wait Long.MAX_VALUE true", true, BootAutoLaunch.isWifiWaitTimedOut(Long.MAX_VALUE))
        checkEq("wifi timeout clamped >=1000ms at 999ms false", false, BootAutoLaunch.isWifiWaitTimedOut(999L, timeoutMs = 100L))
        checkEq("wifi timeout clamped >=1000ms at 1000ms true", true, BootAutoLaunch.isWifiWaitTimedOut(1000L, timeoutMs = -500L))

        // Banner formatting
        check("banner blank label uses fallback", BootAutoLaunch.bannerText("   ", 2, false).contains("приложение"))
        check("banner waiting wifi mentions network", BootAutoLaunch.bannerText("SmartTube", 0, true).contains("ожидание сети"))
        check("banner remainingSec<=0 clamped to 1с", BootAutoLaunch.bannerText("SmartTube", 0, false).contains("1 с"))
        check("banner negative remainingSec clamped to 1с", BootAutoLaunch.bannerText("SmartTube", -9, false).contains("1 с"))
    }

    private fun testModelsEnumsAndRoundTrips() {
        // HomeMode
        checkEq("HomeMode unique codes", HomeMode.entries.size, HomeMode.entries.map { it.code }.toSet().size)
        for (m in HomeMode.entries) checkEq("HomeMode round-trip ${m.name}", m, HomeMode.fromCode(m.code))
        for (bad in intArrayOf(-1, 2, 99, Int.MIN_VALUE, Int.MAX_VALUE)) {
            checkEq("HomeMode unknown $bad -> DOCK", HomeMode.DOCK, HomeMode.fromCode(bad))
        }

        // WallpaperSource
        checkEq("WallpaperSource unique codes", WallpaperSource.entries.size, WallpaperSource.entries.map { it.code }.toSet().size)
        for (ws in WallpaperSource.entries) {
            checkEq("WallpaperSource round-trip ${ws.name}", ws, WallpaperSource.fromCode(ws.code))
            check("WallpaperSource.${ws.name} label non-blank", ws.label.isNotBlank())
        }
        for (bad in intArrayOf(-1, 5, 99, Int.MIN_VALUE, Int.MAX_VALUE)) {
            checkEq("WallpaperSource unknown $bad -> BUILTIN", WallpaperSource.BUILTIN, WallpaperSource.fromCode(bad))
        }
        var curWs = WallpaperSource.BUILTIN
        val visitedWs = LinkedHashSet<WallpaperSource>()
        repeat(WallpaperSource.entries.size) {
            visitedWs.add(curWs)
            curWs = WallpaperSource.next(curWs)
        }
        checkEq("WallpaperSource.next visits all entries once", WallpaperSource.entries.size, visitedWs.size)
        checkEq("WallpaperSource.next wraps to start", WallpaperSource.BUILTIN, curWs)
        checkEq("BUILTIN media perm false", false, WallpaperSource.BUILTIN.requiresMediaPermission())
        checkEq("GRADIENT media perm false", false, WallpaperSource.GRADIENT.requiresMediaPermission())
        checkEq("CUSTOM media perm true", true, WallpaperSource.CUSTOM.requiresMediaPermission())
        checkEq("ALL media perm true", true, WallpaperSource.ALL.requiresMediaPermission())
        checkEq("ONLINE_DAILY media perm false", false, WallpaperSource.ONLINE_DAILY.requiresMediaPermission())
        checkEq("ONLINE_DAILY network true", true, WallpaperSource.ONLINE_DAILY.requiresNetwork())
        checkEq("BUILTIN network false", false, WallpaperSource.BUILTIN.requiresNetwork())
        checkEq("CUSTOM network false", false, WallpaperSource.CUSTOM.requiresNetwork())

        // TopAction
        checkEq("TopAction has 7 entries", 7, TopAction.entries.size)
        for (action in TopAction.entries) {
            check("TopAction.${action.name} has non-blank tooltip", action.tooltip.isNotBlank())
        }
    }

    private fun testWallpaperSourceNextIndexExhaustiveOracle() {
        val currents = intArrayOf(Int.MIN_VALUE, -100, -1, 0, 1, 2, 4, 5, 6, 7, 100, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        val counts = intArrayOf(Int.MIN_VALUE, -5, 0, 1, 2, 5, 13, Int.MAX_VALUE)
        var allMatch = true
        var detail = ""
        for (c in currents) {
            for (n in counts) {
                for (adv in booleanArrayOf(false, true)) {
                    val expected = if (n <= 1) {
                        0
                    } else {
                        val base = if (c < 0) 0L else c.toLong() % n.toLong()
                        val step = if (adv) (base + 1L) % n.toLong() else base
                        step.toInt()
                    }
                    val actual = WallpaperSource.nextIndex(c, n, adv)
                    if (actual != expected) {
                        allMatch = false
                        detail = "c=$c n=$n adv=$adv expected=$expected actual=$actual"
                        break
                    }
                }
            }
        }
        check("WallpaperSource.nextIndex matches exact Long-arithmetic oracle on full matrix", allMatch, detail)
    }

    private fun testWallpaperSourceComputeSampleSizeOracle() {
        // Exact known cases
        checkEq("1080p exact -> 1", 1, WallpaperSource.computeSampleSize(1920, 1080, 1920, 1080))
        checkEq("4K -> 2", 2, WallpaperSource.computeSampleSize(3840, 2160, 1920, 1080))
        checkEq("8K -> 4", 4, WallpaperSource.computeSampleSize(7680, 4320, 1920, 1080))
        checkEq("exact 8MP boundary 4000x2000 for 4K -> 1", 1, WallpaperSource.computeSampleSize(4000, 2000, 3840, 2160))
        checkEq("above 8MP boundary 4001x2000 for 4K -> 2", 2, WallpaperSource.computeSampleSize(4001, 2000, 3840, 2160))
        checkEq("panorama 12000x1200 -> 2", 2, WallpaperSource.computeSampleSize(12000, 1200, 1920, 1080))
        checkEq("extreme panorama 30000x1200 -> 4", 4, WallpaperSource.computeSampleSize(30000, 1200, 1920, 1080))
        checkEq("tall strip 1080x20000 -> 2", 2, WallpaperSource.computeSampleSize(1080, 20000, 1920, 1080))
        checkEq("1px tall ultra-wide safe -> 1", 1, WallpaperSource.computeSampleSize(16_000_000, 1, 1920, 1080))
        checkEq("zero/negative dims -> 1", 1, WallpaperSource.computeSampleSize(0, -100, 1920, 1080))
        checkEq("negative req dims exact sample 2048", 2048, WallpaperSource.computeSampleSize(3840, 2160, -10, 0))

        // Independent iterative reference oracle + mathematical invariants over 300 random geometries
        val rng = Random(0x5A39_2026L)
        var allInvariantsOk = true
        var detail = ""
        val edges = listOf(
            intArrayOf(1, 1, 1920, 1080),
            intArrayOf(Int.MAX_VALUE, 1, 1920, 1080),
            intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, 1920, 1080),
            intArrayOf(100_000, 100_000, 1920, 1080),
            intArrayOf(1920, 1080, 0, 0),
            intArrayOf(-5, 1080, 1920, 1080)
        )
        for (idx in 0 until 300) {
            val (sw, sh, rw, rh) = if (idx < edges.size) {
                edges[idx]
            } else {
                intArrayOf(
                    1 + rng.nextInt(32_000),
                    1 + rng.nextInt(32_000),
                    1 + rng.nextInt(4096),
                    1 + rng.nextInt(2160)
                )
            }
            val s = WallpaperSource.computeSampleSize(sw, sh, rw, rh)
            val isPow2 = s >= 1 && (s and (s - 1)) == 0
            if (!isPow2) {
                allInvariantsOk = false
                detail = "not power of 2: s=$s for ($sw,$sh,$rw,$rh)"
                break
            }
            if (sw > 0 && sh > 0) {
                val tw = maxOf(1, rw)
                val th = maxOf(1, rh)
                val next = s.toLong() * 2L
                val canDouble = next <= Int.MAX_VALUE.toLong() && (sw / next) >= 1L && (sh / next) >= 1L
                val decodedPixels = (sw.toLong() / s.toLong()) * (sh.toLong() / s.toLong())
                if (canDouble && decodedPixels > WallpaperSource.MAX_DECODE_PIXELS) {
                    allInvariantsOk = false
                    detail = "exceeded 8MP cap: s=$s pixels=$decodedPixels for ($sw,$sh)"
                    break
                }
                if (canDouble && (sw / next) >= tw && (sh / next) >= th) {
                    allInvariantsOk = false
                    detail = "under-sampled: s=$s could double for ($sw,$sh,$tw,$th)"
                    break
                }
                if (s > 1) {
                    val prev = s / 2
                    val prevPixels = (sw.toLong() / prev.toLong()) * (sh.toLong() / prev.toLong())
                    val sStillFits = (sw / s) >= tw && (sh / s) >= th
                    if (!sStillFits && prevPixels <= WallpaperSource.MAX_DECODE_PIXELS) {
                        allInvariantsOk = false
                        detail = "over-sampled: s=$s prev=$prev pixels=$prevPixels for ($sw,$sh,$tw,$th)"
                        break
                    }
                }
            }
        }
        check("computeSampleSize satisfies power-of-2, <=8MP cap, and minimality over 300 geometries", allInvariantsOk, detail)
    }

    private fun testSystemStatusSignalBarsVisualKeyAndCleanSsid() {
        // Exact RSSI bar step function across -130..0
        var barsOk = true
        for (rssi in -130..0) {
            val expected = when {
                rssi >= -55 -> 4
                rssi >= -67 -> 3
                rssi >= -77 -> 2
                else -> 1
            }
            val actual = SystemStatus(wifiConnected = true, rssi = rssi).signalBars
            if (actual != expected) barsOk = false
            if (SystemStatus(wifiConnected = false, rssi = rssi).signalBars != 0) barsOk = false
        }
        check("SystemStatus.signalBars exact across all RSSI -130..0", barsOk)

        // Visual key jitter invariance vs visual state sensitivity
        val s1 = SystemStatus(wifiConnected = true, ssid = "HomeWiFi-5G", rssi = -48, linkSpeedMbps = 433)
        val s2 = SystemStatus(wifiConnected = true, ssid = "HomeWiFi-5G", rssi = -55, linkSpeedMbps = 200)
        val s3 = SystemStatus(wifiConnected = true, ssid = "HomeWiFi-5G", rssi = -56, linkSpeedMbps = 433)
        val sEth = SystemStatus(wifiConnected = false, ethernetConnected = true, ip = "192.0.2.10")
        val sBoth = SystemStatus(wifiConnected = true, ethernetConnected = true, ssid = "HomeWiFi-5G", rssi = -50)
        val sOff = SystemStatus()
        checkEq("visualKey ignores RSSI/speed jitter inside 4 bars", s1.visualKey(), s2.visualKey())
        check("visualKey changes across -55/-56 bar boundary", s1.visualKey() != s3.visualKey())
        check("visualKey changes wifi vs eth", s1.visualKey() != sEth.visualKey())
        check("visualKey changes wifi vs offline", s1.visualKey() != sOff.visualKey())
        checkEq("ethernet takes precedence in shortLabel", "LAN", sBoth.shortLabel)
        checkEq("wifi without ssid shortLabel", "Wi-Fi", SystemStatus(wifiConnected = true).shortLabel)
        checkEq("offline shortLabel", "Нет сети", sOff.shortLabel)
        checkEq("isOnline true for wifi", true, s1.isOnline)
        checkEq("isOnline true for eth", true, sEth.isOnline)
        checkEq("isOnline false for offline", false, sOff.isOnline)

        // cleanSsid edge cases
        checkEq("strip quotes", "HomeWiFi-5G", SystemStatus.cleanSsid("\"HomeWiFi-5G\""))
        checkEq("strip outer whitespace and quotes", "HomeWiFi-5G", SystemStatus.cleanSsid("  \"HomeWiFi-5G\"  "))
        checkEq("reject unknown ssid", "", SystemStatus.cleanSsid("<unknown ssid>"))
        checkEq("reject uppercase unknown ssid", "", SystemStatus.cleanSsid("\"<UNKNOWN SSID>\""))
        checkEq("reject 0x", "", SystemStatus.cleanSsid("0x"))
        checkEq("reject quoted 0x", "", SystemStatus.cleanSsid("\"0x\""))
        checkEq("reject null", "", SystemStatus.cleanSsid(null))
        checkEq("reject blank", "", SystemStatus.cleanSsid("   "))
        checkEq("reject empty quotes", "", SystemStatus.cleanSsid("\"\""))
    }

    private fun testAppearanceAndAppEntryInvariants() {
        var ap = AppearanceState()
        for ((i, src) in WallpaperSource.entries.withIndex()) {
            ap = ap.withWallpaperIndex(src, i * 3 + 1)
        }
        for ((i, src) in WallpaperSource.entries.withIndex()) {
            checkEq("AppearanceState preserves index for ${src.name}", i * 3 + 1, ap.wallpaperIndexFor(src))
        }
        checkEq("negative index coerced to 0 on write", 0, ap.withWallpaperIndex(WallpaperSource.ALL, -99).wallpaperIndexFor(WallpaperSource.ALL))
        checkEq(
            "negative map entry coerced to 0 on read",
            0,
            AppearanceState(wallpaperIndices = mapOf(WallpaperSource.BUILTIN to -5)).wallpaperIndexFor(WallpaperSource.BUILTIN)
        )

        val e1 = AppEntry("com.demo", "com.demo.Main", "Demo", isTvApp = true, lastUpdateTime = 12345L)
        val e2 = e1.copy(lastUpdateTime = 12346L)
        checkEq("AppEntry cacheKey format", "com.demo:12345", e1.cacheKey)
        check("AppEntry cacheKey changes on updateTime", e1.cacheKey != e2.cacheKey)
    }

    private fun testDiagnosticsHardwareLineExhaustive() {
        val full = DiagnosticsSnapshot(
            socTempC = 54.3f,
            memAvailMb = 2500L,
            memTotalMb = 4096L,
            uptimeSec = 3720L,
            cpuGov = "interactive",
            cpuFreqMhz = 1200,
            gpuFreqMhz = 400,
            status = SystemStatus()
        ).formatHardwareLine()
        check("full telemetry includes SoC", full.contains("SoC: 54.3 °C"))
        check("full telemetry includes CPU", full.contains("CPU: interactive @ 1200 МГц"))
        check("full telemetry includes GPU", full.contains("GPU: 400 МГц"))
        check("full telemetry includes RAM", full.contains("RAM: 2500/4096 МБ"))
        check("full telemetry includes Uptime", full.contains("Uptime: 1ч 2м"))

        val restricted = DiagnosticsSnapshot(
            socTempC = null,
            memAvailMb = 1500L,
            memTotalMb = 2048L,
            uptimeSec = 600L,
            cpuGov = "?",
            cpuFreqMhz = 0,
            gpuFreqMhz = 0,
            status = SystemStatus()
        ).formatHardwareLine()
        check("restricted telemetry omits SoC", !restricted.contains("SoC"))
        check("restricted telemetry omits CPU ?", !restricted.contains("CPU") && !restricted.contains("?"))
        check("restricted telemetry omits GPU 0", !restricted.contains("GPU"))
        check("restricted telemetry keeps RAM", restricted.contains("RAM: 1500/2048 МБ"))

        val empty = DiagnosticsSnapshot(null, 0L, 0L, 0L, "", 0, 0, SystemStatus()).formatHardwareLine()
        check("completely restricted shows fallback notice", empty.contains("ограничены"))

        // Non-finite SoC temperature MUST be omitted rather than printing NaN / Infinity
        for (badTemp in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val line = DiagnosticsSnapshot(badTemp, 1024L, 2048L, 60L, "schedutil", 1000, 0, SystemStatus()).formatHardwareLine()
            check("non-finite socTempC=$badTemp omitted from hardware line (got: $line)", !line.contains("SoC") && !line.contains("NaN") && !line.contains("Infinity"))
        }
    }

    private fun testTurkishLocaleDeterminismSuite() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))

            // Under tr_TR, Locale.getDefault() maps 'I' -> '\u0131' (dotless i > 'z'), sorting "I-App" after "Zebra".
            val installed = listOf(
                "com.zebra" to "Zebra",
                "com.cap_i" to "I-App",
                "com.low_i" to "i-app",
                "com.izmir" to "İzmir",
                "com.alpha" to "Alpha"
            )
            val ordered = AppOrdering.orderPackageNames(
                installed = installed,
                hidden = emptySet(),
                pinned = emptyList(),
                dockOrder = emptyList(),
                defaultPriority = emptyList()
            )
            val expected = referenceOrderPackageNames(
                installed = installed,
                hidden = emptySet(),
                pinned = emptyList(),
                dockOrder = emptyList(),
                defaultPriority = emptyList()
            )
            checkEq("tr_TR: AppOrdering matches Locale.ROOT oracle", expected, ordered)
            check(
                "tr_TR: I-App sorts before Zebra (got $ordered)",
                ordered.indexOf("com.cap_i") < ordered.indexOf("com.zebra")
            )
            checkEq(
                "tr_TR: I-App & i-app tie-break by packageName",
                listOf("com.cap_i", "com.low_i"),
                ordered.filter { it == "com.cap_i" || it == "com.low_i" }
            )

            checkEq("tr_TR: normalizeMac colon lowercase", "AA:BB:CC:DD:EE:FF", CustomShortcuts.normalizeMac("aa:bb:cc:dd:ee:ff"))
            checkEq("tr_TR: normalizeMac dash mixed", "01:23:45:67:89:AB", CustomShortcuts.normalizeMac("01-23-45-67-89-aB"))
            checkEq("tr_TR: normalizeMac bare", "DE:AD:BE:EF:12:34", CustomShortcuts.normalizeMac("deadbeef1234"))

            val hw = DiagnosticsSnapshot(54.3f, 2048L, 4096L, 3660L, "schedutil", 1200, 400, SystemStatus()).formatHardwareLine()
            check("tr_TR: formatHardwareLine uses decimal dot not comma (got: $hw)", hw.contains("SoC: 54.3 °C") && !hw.contains("54,3"))
            checkEq("tr_TR: NightSchedule.formatSchedule", "09:00–17:00", NightSchedule.formatSchedule(NightConfig(NightMode.AUTO, 9, 17)))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    private fun testAppOrderingDuplicateVisibleAndExtremeIntSuite() {
        // Duplicate visiblePkgs MUST be rejected to prevent pinned-count corruption & duplicate persistence
        checkEq(
            "duplicate visiblePkgs [p1,p1,p2,u1] shift p2 left -> null",
            null,
            AppOrdering.shiftPackageOrder(listOf("p1", "p1", "p2", "u1"), listOf("p1", "p2"), "p2", -1)
        )
        checkEq(
            "duplicate visiblePkgs [p1,p2,p1,u1] shift p2 right -> null",
            null,
            AppOrdering.shiftPackageOrder(listOf("p1", "p2", "p1", "u1"), listOf("p1", "p2"), "p2", +1)
        )
        checkEq(
            "duplicate visiblePkgs [p1,p1,u1] shift p1 right -> null",
            null,
            AppOrdering.shiftPackageOrder(listOf("p1", "p1", "u1"), listOf("p1"), "p1", +1)
        )
        checkEq(
            "duplicate unpinned visiblePkgs [p1,u1,u1] shift u1 right -> null",
            null,
            AppOrdering.shiftPackageOrder(listOf("p1", "u1", "u1"), listOf("p1"), "u1", +1)
        )
        checkEq(
            "duplicate unpinned visiblePkgs [u1,u2,u2] shift u1 right -> null",
            null,
            AppOrdering.shiftPackageOrder(listOf("u1", "u2", "u2"), emptyList(), "u1", +1)
        )

        // Extreme delta overflow tests at idx > 0 in both pinned and unpinned zones
        val canonical = listOf("p1", "p2", "p3", "u1", "u2", "u3")
        val pinned = listOf("p1", "p2", "p3")
        for (targetPkg in listOf("p2", "u2")) {
            for (delta in intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE - 1, Int.MIN_VALUE, Int.MIN_VALUE + 1)) {
                checkEq(
                    "shiftPackageOrder extreme delta=$delta on $targetPkg returns null (no Int wrap)",
                    null,
                    AppOrdering.shiftPackageOrder(canonical, pinned, targetPkg, delta)
                )
            }
        }

        // computeMoveBounds exhaustive extreme-Int matrix checked against Long oracle
        val extremes = intArrayOf(Int.MIN_VALUE, -1, 0, 1, 2, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        var boundsExtremeOk = true
        var detail = ""
        for (size in extremes) {
            for (pinCnt in extremes) {
                for (idx in extremes) {
                    for (isPin in booleanArrayOf(false, true)) {
                        val safeSizeL = maxOf(0L, size.toLong())
                        val safePinL = pinCnt.toLong().coerceIn(0L, safeSizeL)
                        val idxL = idx.toLong()
                        val expected = if (isPin) {
                            if (idxL < 0L || idxL >= safePinL) AppOrdering.MoveBounds(false, false)
                            else AppOrdering.MoveBounds(idxL > 0L, idxL < safePinL - 1L)
                        } else {
                            if (idxL < safePinL || idxL >= safeSizeL) AppOrdering.MoveBounds(false, false)
                            else AppOrdering.MoveBounds(idxL > safePinL, idxL < safeSizeL - 1L)
                        }
                        val actual = AppOrdering.computeMoveBounds(idx, size, pinCnt, isPin)
                        if (actual != expected) {
                            boundsExtremeOk = false
                            detail = "size=$size pinCnt=$pinCnt idx=$idx isPin=$isPin exp=$expected got=$actual"
                            break
                        }
                    }
                    if (!boundsExtremeOk) break
                }
                if (!boundsExtremeOk) break
            }
            if (!boundsExtremeOk) break
        }
        check("computeMoveBounds matches Long oracle across extreme Int.MIN/MAX matrix", boundsExtremeOk, detail)
    }

    private fun testCustomShortcutsSpecialIpv4AndExhaustiveCtlSuite() {
        // Special RFC 1122/5735/6890 non-LAN unicast ranges MUST be rejected by deriveSubnetBroadcast
        val rejectedNonLan = listOf(
            "0.0.0.1", "0.1.2.3", "0.255.255.254",
            "127.0.0.1", "127.0.0.2", "127.255.255.254",
            "224.0.0.1", "239.255.255.250",
            "240.0.0.1", "254.1.2.3", "255.255.255.1", "255.255.255.254"
        )
        for (ip in rejectedNonLan) {
            checkEq("deriveSubnetBroadcast rejects non-LAN IP $ip", null, CustomShortcuts.deriveSubnetBroadcast(ip))
        }

        // Unicast Class A/B/C boundaries MUST be accepted
        checkEq("deriveSubnetBroadcast 1.0.0.1", "1.0.0.255", CustomShortcuts.deriveSubnetBroadcast("1.0.0.1"))
        checkEq("deriveSubnetBroadcast 126.255.255.254", "126.255.255.255", CustomShortcuts.deriveSubnetBroadcast("126.255.255.254"))
        checkEq("deriveSubnetBroadcast 128.0.0.1", "128.0.0.255", CustomShortcuts.deriveSubnetBroadcast("128.0.0.1"))
        checkEq("deriveSubnetBroadcast 223.255.255.254", "223.255.255.255", CustomShortcuts.deriveSubnetBroadcast("223.255.255.254"))

        // Cross-module contract guard: normalizeBroadcastIp keeps 127.0.0.1 for localhost UDP wire tests
        checkEq("normalizeBroadcastIp preserves 127.0.0.1", "127.0.0.1", CustomShortcuts.normalizeBroadcastIp("127.0.0.1"))

        // Exhaustive 33 ASCII CTL/DEL (0x00..0x1F, 0x7F) + NBSP (0xA0) injection at start/mid/end
        val hostileChars = (0x00..0x1F).map { it.toChar() } + '\u007F' + '\u00A0'
        var allCtlRejected = true
        var detail = ""
        for (ch in hostileChars) {
            val badMacVariants = listOf(
                "${ch}10:20:30:40:50:60",
                "10:20:30${ch}:40:50:60",
                "10:20:30:40:50:60${ch}",
                "${ch}10-20-30-40-50-60",
                "102030${ch}405060"
            )
            for (m in badMacVariants) {
                if (CustomShortcuts.normalizeMac(m) != null || CustomShortcuts.buildMagicPacket(m) != null) {
                    allCtlRejected = false
                    detail = "MAC accepted hostile char 0x${ch.code.toString(16)}"
                    break
                }
            }
            val badIpVariants = listOf(
                "${ch}192.0.2.10",
                "192.0.${ch}2.10",
                "192.0.2.10${ch}"
            )
            for (ip in badIpVariants) {
                if (CustomShortcuts.deriveSubnetBroadcast(ip) != null) {
                    allCtlRejected = false
                    detail = "deriveSubnetBroadcast accepted hostile char 0x${ch.code.toString(16)}"
                    break
                }
                if (CustomShortcuts.normalizeBroadcastIp(ip) != WolTarget.DEFAULT_BROADCAST) {
                    allCtlRejected = false
                    detail = "normalizeBroadcastIp accepted hostile char 0x${ch.code.toString(16)}"
                    break
                }
            }
            if (!allCtlRejected) break
        }
        check("CustomShortcuts rejects ALL 33 ASCII CTL/DEL + NBSP in MAC and IPv4 at start/mid/end", allCtlRejected, detail)
    }

    private fun testAdversarialStatusDiagnosticsAndBootBanner() {
        // SystemStatus.cleanSsid: embedded CTL/DEL, case-insensitive 0X, blank quotes, unmatched quotes
        checkEq("cleanSsid strips embedded CTL/ANSI/NUL/DEL", "HomeWiFi[31m", SystemStatus.cleanSsid("\"Home\n\r\tWiFi\u0000\u001B[31m\u007F\""))
        checkEq("cleanSsid rejects uppercase 0X", "", SystemStatus.cleanSsid("0X"))
        checkEq("cleanSsid rejects quoted 0X with CTL", "", SystemStatus.cleanSsid("\n\"0X\"\u0000"))
        checkEq("cleanSsid rejects quoted whitespace", "", SystemStatus.cleanSsid("\"   \""))
        checkEq("cleanSsid rejects pure CTL/DEL", "", SystemStatus.cleanSsid("\u0000\u001F\u007F"))
        checkEq("cleanSsid preserves unmatched leading quote", "\"Home", SystemStatus.cleanSsid("\"Home"))
        var allSsidCtlStripped = true
        for (code in (0x00..0x1F) + 0x7F) {
            val res = SystemStatus.cleanSsid("\"A${code.toChar()}B\"")
            if (res != "AB" || res.any { it.code < 0x20 || it.code == 0x7F }) {
                allSsidCtlStripped = false
                break
            }
        }
        check("cleanSsid strips all 33 ASCII CTL/DEL characters cleanly", allSsidCtlStripped)

        // SystemStatus.shortLabel & extreme RSSI
        checkEq("blank ssid falls back to Wi-Fi", "Wi-Fi", SystemStatus(wifiConnected = true, ssid = "   ").shortLabel)
        checkEq("padded ssid trimmed in shortLabel", "Home-5G", SystemStatus(wifiConnected = true, ssid = "  Home-5G  ").shortLabel)
        checkEq("RSSI Int.MIN_VALUE connected -> 1 bar", 1, SystemStatus(wifiConnected = true, rssi = Int.MIN_VALUE).signalBars)
        checkEq("RSSI Int.MAX_VALUE connected -> 4 bars", 4, SystemStatus(wifiConnected = true, rssi = Int.MAX_VALUE).signalBars)
        checkEq("RSSI Int.MAX_VALUE disconnected -> 0 bars", 0, SystemStatus(wifiConnected = false, rssi = Int.MAX_VALUE).signalBars)

        // DiagnosticsSnapshot.formatHardwareLine: -0.0 °C, RAM clamping, negative/max uptime, CTL cpuGov
        val negZeroLine = DiagnosticsSnapshot(-0.0f, 1024L, 2048L, 60L, "schedutil", 1000, 0, SystemStatus()).formatHardwareLine()
        check("socTempC=-0.0f prints 0.0 °C not -0.0 °C (got: $negZeroLine)", negZeroLine.contains("SoC: 0.0 °C") && !negZeroLine.contains("-0.0"))
        val tinyNegLine = DiagnosticsSnapshot(-0.04f, 1024L, 2048L, 60L, "schedutil", 1000, 0, SystemStatus()).formatHardwareLine()
        check("socTempC=-0.04f prints 0.0 °C not -0.0 °C (got: $tinyNegLine)", tinyNegLine.contains("SoC: 0.0 °C") && !tinyNegLine.contains("-0.0"))
        val realNegLine = DiagnosticsSnapshot(-0.05f, 1024L, 2048L, 60L, "schedutil", 1000, 0, SystemStatus()).formatHardwareLine()
        check("socTempC=-0.05f prints -0.1 °C (got: $realNegLine)", realNegLine.contains("SoC: -0.1 °C"))

        val negRam = DiagnosticsSnapshot(null, -50L, 4096L, 0L, "", 0, 0, SystemStatus()).formatHardwareLine()
        checkEq("negative memAvailMb clamped to 0", "RAM: 0/4096 МБ", negRam)
        val overRam = DiagnosticsSnapshot(null, 9999L, 4096L, 0L, "", 0, 0, SystemStatus()).formatHardwareLine()
        checkEq("memAvailMb > memTotalMb clamped to memTotalMb", "RAM: 4096/4096 МБ", overRam)

        val negUp = DiagnosticsSnapshot(null, 0L, 0L, -10L, "schedutil", 0, 0, SystemStatus()).formatHardwareLine()
        check("negative uptime omitted", !negUp.contains("Uptime"))
        val maxUp = DiagnosticsSnapshot(null, 0L, 0L, Long.MAX_VALUE, "", 0, 0, SystemStatus()).formatHardwareLine()
        check("Long.MAX_VALUE uptime formats without overflow (got: $maxUp)", maxUp.startsWith("Uptime: 2562047788015215ч 30м"))

        val evilGov = DiagnosticsSnapshot(null, 0L, 0L, 0L, "  sched\nutil\u0000\u001B\u007F  ", 1200, 0, SystemStatus()).formatHardwareLine()
        checkEq("cpuGov strips CTL/DEL and trims", "CPU: schedutil @ 1200 МГц", evilGov)
        val ctlQuestionGov = DiagnosticsSnapshot(null, 0L, 0L, 0L, "\n?\u0000", 0, 0, SystemStatus()).formatHardwareLine()
        check("CTL-wrapped '?' cpuGov omitted", !ctlQuestionGov.contains("CPU"))

        // BootAutoLaunch.bannerText CTL strip/trim & extreme totalSec
        val cleanBanner = BootAutoLaunch.bannerText("  Smart\nTube\r\u0000\u001B\u007F  ", 2, false)
        check("bannerText strips CTL/DEL and trims (got: $cleanBanner)", cleanBanner.startsWith("Автозапуск SmartTube через 2 с") && cleanBanner.none { it.code < 0x20 || it.code == 0x7F })
        val ctlOnlyBanner = BootAutoLaunch.bannerText("\n\t\u0000\u007F", 2, true)
        check("bannerText pure CTL falls back to приложение", ctlOnlyBanner.startsWith("Автозапуск приложение: ожидание сети"))
        checkEq("countdownRemainingSec totalSec=Int.MAX_VALUE at 0ms", Int.MAX_VALUE, BootAutoLaunch.countdownRemainingSec(0L, totalSec = Int.MAX_VALUE))
        checkEq("countdownRemainingSec totalSec=Int.MAX_VALUE at 1000ms", Int.MAX_VALUE - 1, BootAutoLaunch.countdownRemainingSec(1000L, totalSec = Int.MAX_VALUE))
        checkEq("countdownRemainingSec totalSec=Int.MAX_VALUE at Long.MAX_VALUE", 0, BootAutoLaunch.countdownRemainingSec(Long.MAX_VALUE, totalSec = Int.MAX_VALUE))
    }
}
