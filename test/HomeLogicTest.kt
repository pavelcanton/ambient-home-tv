package com.will.ambienthome.model

import java.io.File
import java.security.MessageDigest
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

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        val hex = dig.joinToString("") { "%02x".format(it) }
        println("TEST_FILE=$fileName TEST_FILE_SHA256=$hex")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (onlyId != null) {
            printTestFileSha256("HomeLogicTest.kt")
            when (onlyId) {
                "BUG-013" -> testCc7Bug013ApplyDockOpInvariants()
                "BUG-014" -> testCc7Bug014MulticastMacSot()
                "PROTO-008" -> testCc7Proto008WolMulticastProtocolParity()
                "BUG-075" -> testCc7Bug075BackupCodecWolMacBroadcastAndWarnings()
                "BUG-076" -> testCc7Bug076BackupCodecSelfPackageStrip()
                "SEC-038" -> testCc7Sec038SanitizeTextLinearCombiningMarks()
                "BUG-074" -> testCc7Bug074TogglePinnedPackageSsot()
                "SEC-037" -> testCc7Sec037UnicodeBidiSanitizationAndBootTrigger()
                "SEC-039" -> testCc7Sec039CustomShortcutsLanOnlyBroadcast()
                "BUG-052" -> testCc7R2Bug052DecodeBootNoBasePackageLeak()
                "BUG-128" -> testCc7R2Bug128LayoutCapAfterSelfAndHiddenFilter()
                "BUG-130" -> testCc7R2Bug130SanitizeTextUnicodeLeadingSpaces()
                "BUG-131" -> testCc7R2Bug131BackupEncodeNormalizationRoundTrip()
                "BUG-004" -> testCc7R2Bug004MergeRestoredStateStampsBootId()
                "BUG-060" -> testCc7R2Bug060RemoteEventHdmiWakeSignal()
                "UX-QW-03" -> testCc7R2UxQw03BackupDiffStatesAndWarnings()
                "UX-QW-04" -> testCc7R2UxQw04LocalizedBackupLabels()
                "PROTO-001" -> testCc7R2Proto001AndBug055ProtectedPackagesAndUid()
                "BUG-055" -> testCc7R2Proto001AndBug055ProtectedPackagesAndUid()
                "SEC-044" -> testCc7R2Sec044WallpaperFilenameRejectsKelvinSign()
                "PROTO-014" -> testCc7R2Proto014HttpHostRejectsNonCanonicalIpv4AndNumericTld()
                "MATH-008" -> testCc7R2Math008Rfc1123LongYearClamp()
                "PROTO-017" -> testCc7R2Proto017TransferEncodingTokenGrammar()
                "SEC-007" -> testCc7R2Sec007BridgeResolverAncestorSymlinkAndJunction()
                "FEAT-QW-02" -> testCc7R2FeatQw02RemoteConfigAppearanceAndNightDim()
                "BUG-062" -> testCc7R2Bug062ManifestLegacyExternalStorage()
                "LEGAL-002" -> testCc7R2Legal002ThirdPartyNoticesWikimediaAndWallpapers()
                "LEGAL-003" -> testCc7R2Legal003ThirdPartyNoticesOpenMeteo()
                "CC7P42_UX_QW_01" -> testCc7P42UxQw01AppOrderingMoveToStart()
                "CC7P42_PROTO_011" -> testCc7P42Proto011IcoFullPngValidationAndBitDepth()
                else -> {
                    System.err.println("Unknown --only ID for HomeLogicTest: $onlyId")
                    System.exit(2)
                }
            }
            println("HomeLogicTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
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
        testWave4CoreModelContracts()
        testWave42B1ModelSpecs()
        testCc7Bug013ApplyDockOpInvariants()
        testCc7Bug014MulticastMacSot()
        testCc7Proto008WolMulticastProtocolParity()
        testCc7Bug075BackupCodecWolMacBroadcastAndWarnings()
        testCc7Bug076BackupCodecSelfPackageStrip()
        testCc7Sec038SanitizeTextLinearCombiningMarks()
        testCc7Bug074TogglePinnedPackageSsot()
        testCc7Sec037UnicodeBidiSanitizationAndBootTrigger()
        testCc7Sec039CustomShortcutsLanOnlyBroadcast()
        testCc7R2Bug052DecodeBootNoBasePackageLeak()
        testCc7R2Bug128LayoutCapAfterSelfAndHiddenFilter()
        testCc7R2Bug130SanitizeTextUnicodeLeadingSpaces()
        testCc7R2Bug131BackupEncodeNormalizationRoundTrip()
        testCc7R2Bug004MergeRestoredStateStampsBootId()
        testCc7R2Bug060RemoteEventHdmiWakeSignal()
        testCc7R2UxQw03BackupDiffStatesAndWarnings()
        testCc7R2UxQw04LocalizedBackupLabels()
        testCc7R2Proto001AndBug055ProtectedPackagesAndUid()
        testCc7R2Sec044WallpaperFilenameRejectsKelvinSign()
        testCc7R2Proto014HttpHostRejectsNonCanonicalIpv4AndNumericTld()
        testCc7R2Math008Rfc1123LongYearClamp()
        testCc7R2Proto017TransferEncodingTokenGrammar()
        testCc7R2Sec007BridgeResolverAncestorSymlinkAndJunction()
        testCc7R2FeatQw02RemoteConfigAppearanceAndNightDim()
        testCc7R2Bug062ManifestLegacyExternalStorage()
        testCc7R2Legal002ThirdPartyNoticesWikimediaAndWallpapers()
        testCc7R2Legal003ThirdPartyNoticesOpenMeteo()
        testCc7P42UxQw01AppOrderingMoveToStart()
        testCc7P42Proto011IcoFullPngValidationAndBitDepth()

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
        checkEq("dash mixed normalized", "02:23:45:67:89:AB", CustomShortcuts.normalizeMac("02-23-45-67-89-aB"))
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
            bytes[0] = (bytes[0].toInt() and 0xFE).toByte()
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
        checkEq("WAN 1.0.0.255 rejected -> default", WolTarget.DEFAULT_BROADCAST, CustomShortcuts.normalizeBroadcastIp("1.0.0.255"))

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

        // Valid LAN subnet derivations
        checkEq("derive /24 from LAN host .1", "192.168.2.255", CustomShortcuts.deriveSubnetBroadcast("192.168.2.1"))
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
        checkEq("self-package com.will.ambienthome never triggers", false, BootAutoLaunch.shouldTrigger("boot-2", base.copy(packageName = "com.will.ambienthome")))
        checkEq("self-package uppercase/padded never triggers", false, BootAutoLaunch.shouldTrigger("boot-2", base.copy(packageName = "  COM.WILL.AMBIENTHOME  ")))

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
                val sL = s.toLong()
                val decW = (sw.toLong() + sL - 1L) / sL
                val decH = (sh.toLong() + sL - 1L) / sL
                val withinBudget = decW <= WallpaperWeatherHelpers.MAX_DECODED_AXIS &&
                    decH <= WallpaperWeatherHelpers.MAX_DECODED_AXIS &&
                    decW <= WallpaperSource.MAX_DECODE_PIXELS / decH
                if (canDouble && !withinBudget) {
                    allInvariantsOk = false
                    detail = "exceeded ceiling 8MP/16384 cap: s=$s dec=${decW}x$decH for ($sw,$sh)"
                    break
                }
                if (canDouble && (sw / next) >= tw && (sh / next) >= th) {
                    allInvariantsOk = false
                    detail = "under-sampled: s=$s could double for ($sw,$sh,$tw,$th)"
                    break
                }
                if (s > 1) {
                    val prev = s / 2
                    val pL = prev.toLong()
                    val prevW = (sw.toLong() + pL - 1L) / pL
                    val prevH = (sh.toLong() + pL - 1L) / pL
                    val prevWithinBudget = prevW <= WallpaperWeatherHelpers.MAX_DECODED_AXIS &&
                        prevH <= WallpaperWeatherHelpers.MAX_DECODED_AXIS &&
                        prevW <= WallpaperSource.MAX_DECODE_PIXELS / prevH
                    val sStillFits = (sw / s) >= tw && (sh / s) >= th
                    if (!sStillFits && prevWithinBudget) {
                        allInvariantsOk = false
                        detail = "over-sampled: s=$s prev=$prev dec=${prevW}x$prevH for ($sw,$sh,$tw,$th)"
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
            checkEq("tr_TR: normalizeMac dash mixed", "02:23:45:67:89:AB", CustomShortcuts.normalizeMac("02-23-45-67-89-aB"))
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

        // RFC 1918 / RFC 3927 LAN boundaries MUST be accepted; WAN / loopback MUST be rejected (SEC-039)
        checkEq("deriveSubnetBroadcast 10.0.0.1", "10.0.0.255", CustomShortcuts.deriveSubnetBroadcast("10.0.0.1"))
        checkEq("deriveSubnetBroadcast 172.16.0.1", "172.16.0.255", CustomShortcuts.deriveSubnetBroadcast("172.16.0.1"))
        checkEq("deriveSubnetBroadcast 172.31.255.254", "172.31.255.255", CustomShortcuts.deriveSubnetBroadcast("172.31.255.254"))
        checkEq("deriveSubnetBroadcast 169.254.1.1", "169.254.1.255", CustomShortcuts.deriveSubnetBroadcast("169.254.1.1"))
        checkEq("deriveSubnetBroadcast rejects WAN 1.0.0.1", null, CustomShortcuts.deriveSubnetBroadcast("1.0.0.1"))
        checkEq("deriveSubnetBroadcast rejects WAN 126.255.255.254", null, CustomShortcuts.deriveSubnetBroadcast("126.255.255.254"))
        checkEq("deriveSubnetBroadcast rejects WAN 128.0.0.1", null, CustomShortcuts.deriveSubnetBroadcast("128.0.0.1"))
        checkEq("deriveSubnetBroadcast rejects WAN 223.255.255.254", null, CustomShortcuts.deriveSubnetBroadcast("223.255.255.254"))

        // SEC-039 LAN-only policy: normalizeBroadcastIp rejects loopback 127.0.0.1 -> DEFAULT_BROADCAST
        checkEq("normalizeBroadcastIp rejects loopback 127.0.0.1 -> default", WolTarget.DEFAULT_BROADCAST, CustomShortcuts.normalizeBroadcastIp("127.0.0.1"))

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

    private fun testWave4CoreModelContracts() {
        // WallpaperSource.nextIndex(delta) forward/backward wrap + backward compat
        checkEq("nextIndex delta=0 stays", 2, WallpaperSource.nextIndex(2, 5, 0))
        checkEq("nextIndex delta=+1 advances", 3, WallpaperSource.nextIndex(2, 5, +1))
        checkEq("nextIndex delta=+1 wraps", 0, WallpaperSource.nextIndex(4, 5, +1))
        checkEq("nextIndex delta=-1 steps back", 1, WallpaperSource.nextIndex(2, 5, -1))
        checkEq("nextIndex delta=-1 wraps from 0", 4, WallpaperSource.nextIndex(0, 5, -1))
        checkEq("nextIndex delta=-7 wraps mod count", 0, WallpaperSource.nextIndex(2, 5, -7))
        checkEq("nextIndex Int.MAX_VALUE delta no overflow", Math.floorMod(2L + Int.MAX_VALUE.toLong(), 5L).toInt(), WallpaperSource.nextIndex(2, 5, Int.MAX_VALUE))
        checkEq("nextIndex Int.MIN_VALUE delta no overflow", Math.floorMod(2L + Int.MIN_VALUE.toLong(), 5L).toInt(), WallpaperSource.nextIndex(2, 5, Int.MIN_VALUE))
        checkEq("nextIndex Int.MAX_VALUE current + 1 no overflow", Math.floorMod(Int.MAX_VALUE.toLong() + 1L, 7L).toInt(), WallpaperSource.nextIndex(Int.MAX_VALUE, 7, +1))
        checkEq("nextIndex empty count -> 0", 0, WallpaperSource.nextIndex(3, 0, -1))
        checkEq("nextIndex compat advance=true matches delta=+1", WallpaperSource.nextIndex(3, 5, +1), WallpaperSource.nextIndex(3, 5, advance = true))
        checkEq("nextIndex compat advance=false matches delta=0", WallpaperSource.nextIndex(3, 5, 0), WallpaperSource.nextIndex(3, 5, advance = false))

        // Decoupled DEFAULT_BROADCAST (model cycle broken)
        checkEq("WolTarget.DEFAULT_BROADCAST matches CustomShortcuts", CustomShortcuts.DEFAULT_BROADCAST, WolTarget.DEFAULT_BROADCAST)

        // V-04 & T1-1.8: AppOrdering.applyDockOp hidden guards & unified reset(includeHidden)
        val vis = listOf("com.a.one", "com.b.two")
        val layoutWithHidden = AppsLayoutState(
            dockOrder = listOf("com.b.two", "com.a.one"),
            pinnedPackages = listOf("com.b.two"),
            hiddenPackages = setOf("com.c.hidden")
        )
        checkEq("applyDockOp rejects pin on hidden pkg", null, AppOrdering.applyDockOp(layoutWithHidden, "pin", "com.c.hidden", "", vis))
        checkEq("applyDockOp rejects move on hidden pkg", null, AppOrdering.applyDockOp(layoutWithHidden, "move", "com.c.hidden", "up", vis))
        val resetDefault = AppOrdering.applyDockOp(layoutWithHidden, "reset", "", "", vis)
        checkEq("reset(default) clears dockOrder & pinned but preserves hidden", AppsLayoutState(hiddenPackages = setOf("com.c.hidden")), resetDefault)
        val resetAll = AppOrdering.applyDockOp(layoutWithHidden, "reset", "", "", vis, includeHidden = true)
        checkEq("reset(includeHidden=true) clears hidden too", AppsLayoutState(), resetAll)
    }

    private fun testWave42B1ModelSpecs() {
        // [PROTO-026] WebRemoteProtocol.validateOpenUrl scheme normalization & malformed host/port rejection
        checkEq("[PROTO-026] validateOpenUrl lowercases HTTPS://", "https://example.com/Path?A=1", WebRemoteProtocol.validateOpenUrl("HTTPS://example.com/Path?A=1").first)
        checkEq("[PROTO-026] validateOpenUrl lowercases HtTpS://", "https://YouTube.com/x", WebRemoteProtocol.validateOpenUrl("HtTpS://YouTube.com/x").first)
        checkEq("[PROTO-026] validateOpenUrl lowercases HTTP://", "http://192.168.1.5:8080/a", WebRemoteProtocol.validateOpenUrl("HTTP://192.168.1.5:8080/a").first)
        checkEq("[PROTO-026] validateOpenUrl rejects trailing-dot IPv4", null, WebRemoteProtocol.validateOpenUrl("http://8.8.8.8./").first)
        checkEq("[PROTO-026] validateOpenUrl rejects empty port", null, WebRemoteProtocol.validateOpenUrl("http://example.com:/x").first)
        checkEq("[PROTO-026] validateOpenUrl rejects port > 65535", null, WebRemoteProtocol.validateOpenUrl("http://example.com:70000/x").first)

        // [BUG-052][BUG-075] AppOrdering.applyDockOp mutual exclusion, blank/trim self-hide, corrupt visiblePkgs
        val baseVis = listOf("com.a.one", "com.b.two", "com.c.three")
        val baseLayout = AppsLayoutState(
            dockOrder = baseVis,
            pinnedPackages = listOf("com.a.one"),
            hiddenPackages = emptySet()
        )
        val hidPinned = AppOrdering.applyDockOp(baseLayout, "hide", "com.a.one", "", baseVis)
        check("[BUG-052] hide on pinned removes pkg from pinnedPackages", hidPinned != null && "com.a.one" !in hidPinned.pinnedPackages && "com.a.one" in hidPinned.hiddenPackages, "got=$hidPinned")
        check("[BUG-052] hide removes pkg from dockOrder", hidPinned != null && "com.a.one" !in hidPinned.dockOrder, "got=$hidPinned")
        checkEq("[BUG-052] hide trims self-hide guard", null, AppOrdering.applyDockOp(baseLayout, "hide", " com.will.ambienthome ", "", baseVis))
        checkEq("[BUG-052] pin rejects blank whitespace pkg", null, AppOrdering.applyDockOp(baseLayout, "pin", "   ", "", baseVis))
        checkEq("[BUG-052] hide rejects blank whitespace pkg", null, AppOrdering.applyDockOp(baseLayout, "hide", "  ", "", baseVis))
        checkEq("[BUG-052] unpin rejects blank whitespace pkg", null, AppOrdering.applyDockOp(baseLayout, "unpin", "", "", baseVis))
        checkEq("[BUG-052] unhide rejects blank whitespace pkg", null, AppOrdering.applyDockOp(baseLayout, "unhide", " ", "", baseVis))
        val pinTrimmed = AppOrdering.applyDockOp(baseLayout, "pin", " com.c.three ", "", baseVis)
        check("[BUG-052] pin trims padded pkg cleanly", pinTrimmed != null && "com.c.three" in pinTrimmed.pinnedPackages && " com.c.three " !in pinTrimmed.pinnedPackages, "got=$pinTrimmed")
        checkEq("[BUG-052] pin rejects trailing newline CTL char pkg", null, AppOrdering.applyDockOp(baseLayout, "pin", "com.c.three\n", "", baseVis))
        check("[BUG-052] hide rejects leading NUL CTL char pkg", AppOrdering.applyDockOp(baseLayout, "hide", "\u0000com.b.two", "", baseVis) == null)
        val dupVis = listOf("com.a.one", "com.b.two", "com.b.two")
        checkEq("[BUG-052][BUG-075] move rejects duplicate visiblePkgs -> null", null, AppOrdering.applyDockOp(baseLayout, "move", "com.b.two", "up", dupVis))
        val badPartition = listOf("com.b.two", "com.a.one", "com.c.three")
        checkEq("[BUG-052][BUG-075] move rejects pinned-after-unpinned visiblePkgs -> null", null, AppOrdering.applyDockOp(baseLayout, "move", "com.c.three", "up", badPartition))

        // [ARCH-005] WebRemoteIcons defensive copies + MiniQr.Matrix constructor validation
        val iconsList = listOf(
            "svgBytes" to { WebRemoteIcons.svgBytes },
            "png192Bytes" to { WebRemoteIcons.png192Bytes },
            "png512Bytes" to { WebRemoteIcons.png512Bytes },
            "appleTouchPngBytes" to { WebRemoteIcons.appleTouchPngBytes },
            "faviconIcoBytes" to { WebRemoteIcons.faviconIcoBytes },
            "manifestBytes" to { WebRemoteIcons.manifestBytes }
        )
        for ((name, getter) in iconsList) {
            val first = getter()
            val second = getter()
            check("[ARCH-005] WebRemoteIcons.$name returns defensive copy (!==)", first !== second)
            val savedByte = first[0]
            first[0] = (savedByte.toInt() xor 0xFF).toByte()
            val after = getter()
            checkEq("[ARCH-005] mutating returned WebRemoteIcons.$name does not corrupt singleton", savedByte, after[0])
        }
        var badMatrixThrew = false
        try { MiniQr.Matrix(1, 21, BooleanArray(1)) } catch (_: IllegalArgumentException) { badMatrixThrew = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects short modules array", true, badMatrixThrew)
        var badVerThrew = false
        try { MiniQr.Matrix(0, 21, BooleanArray(21 * 21)) } catch (_: IllegalArgumentException) { badVerThrew = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects version=0", true, badVerThrew)
        var badSizeThrew = false
        try { MiniQr.Matrix(1, 0, BooleanArray(0)) } catch (_: IllegalArgumentException) { badSizeThrew = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects size=0", true, badSizeThrew)
        var overflow65536Threw = false
        try { MiniQr.Matrix(1, 65536, BooleanArray(0)) } catch (_: IllegalArgumentException) { overflow65536Threw = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects 32-bit overflow size=65536", true, overflow65536Threw)
        var overflow46341Threw = false
        try { MiniQr.Matrix(1, 46341, BooleanArray(0)) } catch (_: IllegalArgumentException) { overflow46341Threw = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects 32-bit overflow size=46341", true, overflow46341Threw)
        var mismatchVerSizeThrew = false
        try { MiniQr.Matrix(1, 25, BooleanArray(25 * 25)) } catch (_: IllegalArgumentException) { mismatchVerSizeThrew = true }
        checkEq("[ARCH-005] MiniQr.Matrix rejects version=1 with mismatched size=25", true, mismatchVerSizeThrew)
        var validV40Ok = true
        try {
            val m40 = MiniQr.Matrix(40, 177, BooleanArray(177 * 177))
            if (m40.get(0, 0) || m40.get(176, 176)) validV40Ok = false
        } catch (_: Throwable) { validV40Ok = false }
        checkEq("[ARCH-005] MiniQr.Matrix accepts valid v40 (177x177)", true, validV40Ok)

        // [BUG-076] MiniJson.stringify arrays + parseAnyResult null vs parse error
        checkEq("[BUG-076] stringify(intArrayOf(1,2,3))", "[1,2,3]", MiniJson.stringify(intArrayOf(1, 2, 3)))
        checkEq("[BUG-076] stringify(longArrayOf(10L,20L))", "[10,20]", MiniJson.stringify(longArrayOf(10L, 20L)))
        checkEq("[BUG-076] stringify(booleanArrayOf(true,false))", "[true,false]", MiniJson.stringify(booleanArrayOf(true, false)))
        checkEq("[BUG-076] stringify(doubleArrayOf(1.5,Double.NaN))", "[1.5,null]", MiniJson.stringify(doubleArrayOf(1.5, Double.NaN)))
        checkEq("[BUG-076] stringify(floatArrayOf(2.5f))", "[2.5]", MiniJson.stringify(floatArrayOf(2.5f)))
        checkEq("[BUG-076] stringify(shortArrayOf(3,4))", "[3,4]", MiniJson.stringify(shortArrayOf(3, 4)))
        checkEq("[BUG-076] stringify(byteArrayOf(5,6))", "[5,6]", MiniJson.stringify(byteArrayOf(5, 6)))
        checkEq("[BUG-076] stringify(arrayOf(a,b))", "[\"a\",\"b\"]", MiniJson.stringify(arrayOf("a", "b")))
        val parseResMethod = MiniJson::class.java.declaredMethods.firstOrNull { it.name == "parseAnyResult" && it.parameterCount == 1 }
        check("[BUG-076] MiniJson.parseAnyResult exists", parseResMethod != null)
        if (parseResMethod != null) {
            val nullRes = parseResMethod.invoke(MiniJson, "null")
            val badRes = parseResMethod.invoke(MiniJson, "{bad")
            check("[BUG-076] parseAnyResult('null') != parseAnyResult('{bad')", nullRes != null && badRes != null && nullRes != badRes && nullRes.javaClass.simpleName == "Ok" && badRes.javaClass.simpleName == "Invalid", "nullRes=$nullRes badRes=$badRes")
        }

        // [PROTO-031] WebRemoteIcons.buildIcoWrappingPng IHDR validation & size <= 256
        val fav = WebRemoteIcons.faviconIcoBytes
        check("[PROTO-031] faviconIcoBytes 32x32 header valid", fav.size > 46 && (fav[6].toInt() and 0xFF) == 32 && (fav[7].toInt() and 0xFF) == 32)
        val ico256 = WebRemoteIcons.buildIcoWrappingPng(WebRemoteIcons.renderIconPng(256), 256)
        check("[PROTO-031] 256x256 ICO writes bWidth=0 bHeight=0", (ico256[6].toInt() and 0xFF) == 0 && (ico256[7].toInt() and 0xFF) == 0)
        var ico512Threw = false
        try { WebRemoteIcons.buildIcoWrappingPng(WebRemoteIcons.renderIconPng(512), 512) } catch (_: IllegalArgumentException) { ico512Threw = true }
        checkEq("[PROTO-031] buildIcoWrappingPng rejects 512px PNG", true, ico512Threw)
        var ico0Threw = false
        try { WebRemoteIcons.buildIcoWrappingPng(WebRemoteIcons.renderIconPng(16), 0) } catch (_: IllegalArgumentException) { ico0Threw = true }
        checkEq("[PROTO-031] buildIcoWrappingPng rejects size=0 mismatch", true, ico0Threw)
        var icoMismatchThrew = false
        try { WebRemoteIcons.buildIcoWrappingPng(WebRemoteIcons.renderIconPng(32), 64) } catch (_: IllegalArgumentException) { icoMismatchThrew = true }
        checkEq("[PROTO-031] buildIcoWrappingPng rejects size!=IHDR mismatch", true, icoMismatchThrew)

        // [PROTO-029] WebRemoteProtocol.isValidPackageName unified Java/Android identifier segments
        for (badPkg in listOf("123.456", "com.99app", "9com.app", "_com.app", "com._app", "a", "com..app", ".com.app", "com.app.")) {
            checkEq("[PROTO-029] isValidPackageName rejects '$badPkg'", false, WebRemoteProtocol.isValidPackageName(badPkg))
        }
        for (goodPkg in listOf("com.example.app", "org.smarttube.stable", "ru.kinopoisk.tv_1")) {
            checkEq("[PROTO-029] isValidPackageName accepts '$goodPkg'", true, WebRemoteProtocol.isValidPackageName(goodPkg))
        }

        // [BUG-079][BUG-082][PROTO-019] WebRemoteProtocol.hasValidImageUpload enforces >=64B floor & structural PNG validity
        val uploadCheck = WebRemoteProtocol::class.java.declaredMethods.firstOrNull { it.name == "hasValidImageUpload" && it.parameterCount == 2 }
        check("[BUG-079][BUG-082] WebRemoteProtocol.hasValidImageUpload exists", uploadCheck != null)
        if (uploadCheck != null) {
            val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0)
            val zeroPad64 = ByteArray(64).apply { tinyPng.copyInto(this, 0) }
            val okPng = run {
                val out = java.io.ByteArrayOutputStream(80)
                out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                fun putBe32(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte() }
                fun chunk(t: String, d: ByteArray) {
                    val tb = t.toByteArray(Charsets.US_ASCII); val l4 = ByteArray(4); putBe32(l4, 0, d.size)
                    out.write(l4); out.write(tb); out.write(d)
                    val c4 = ByteArray(4); putBe32(c4, 0, java.util.zip.CRC32().apply { update(tb); update(d) }.value.toInt()); out.write(c4)
                }
                val ihdr = ByteArray(13).apply { putBe32(this, 0, 1); putBe32(this, 4, 1); this[8] = 8; this[9] = 2 }
                val zOut = java.io.ByteArrayOutputStream(); val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
                try {
                    def.setInput(byteArrayOf(0, 10, 20, 30)); def.finish(); val b = ByteArray(64)
                    while (!def.finished()) { val n = def.deflate(b); if (n > 0) zOut.write(b, 0, n) else break }
                } finally { def.end() }
                chunk("IHDR", ihdr); chunk("IDAT", zOut.toByteArray()); chunk("IEND", ByteArray(0))
                out.toByteArray()
            }
            checkEq("[BUG-079][BUG-082] 16B PNG rejected by hasValidImageUpload", false, uploadCheck.invoke(WebRemoteProtocol, tinyPng, "a.png"))
            checkEq("[BUG-079][BUG-082][PROTO-019] 64B magic-only PNG rejected by hasValidImageUpload", false, uploadCheck.invoke(WebRemoteProtocol, zeroPad64, "a.png"))
            checkEq("[BUG-079][BUG-082][PROTO-019] minimal structural PNG accepted by hasValidImageUpload", true, uploadCheck.invoke(WebRemoteProtocol, okPng, "a.png"))
        }

        // [BUG-093] AppOrdering.togglePinnedPackage SSOT matches applyDockOp('pin') append order
        val toggleMethod = AppOrdering::class.java.declaredMethods.firstOrNull { it.name == "togglePinnedPackage" && it.parameterCount == 2 }
        check("[BUG-093] AppOrdering.togglePinnedPackage SSOT exists", toggleMethod != null)
        if (toggleMethod != null) {
            val webPin = AppOrdering.applyDockOp(AppsLayoutState(pinnedPackages = listOf("com.a.one", "com.b.two")), "pin", "com.c.three", "", emptyList())?.pinnedPackages
            val tvPin = toggleMethod.invoke(AppOrdering, listOf("com.a.one", "com.b.two"), "com.c.three")
            checkEq("[BUG-093] AppOrdering TV togglePinnedPackage == Web applyDockOp('pin')", webPin, tvPin)
            checkEq("[BUG-052] togglePinnedPackage rejects trailing newline CTL char pkg", listOf("com.a.one"), toggleMethod.invoke(AppOrdering, listOf("com.a.one"), "com.c.three\n"))
        }

        // [BUG-094] AppOrdering.applyDockOp enforces MAX_LAYOUT_ITEMS (512) cap
        val full512 = (1..512).map { "com.app.p$it" }
        val fullPinLayout = AppsLayoutState(pinnedPackages = full512)
        checkEq("[BUG-094] applyDockOp rejects 513th pin -> null", null, AppOrdering.applyDockOp(fullPinLayout, "pin", "com.app.overflow", "", emptyList()))
        checkEq("[BUG-094] applyDockOp allows idempotent re-pin at 512", fullPinLayout, AppOrdering.applyDockOp(fullPinLayout, "pin", "com.app.p1", "", emptyList()))
        val fullHideLayout = AppsLayoutState(hiddenPackages = full512.toSet())
        checkEq("[BUG-094] applyDockOp rejects 513th hide -> null", null, AppOrdering.applyDockOp(fullHideLayout, "hide", "com.app.overflow", "", emptyList()))
    }

    private fun testCc7Bug013ApplyDockOpInvariants() {
        val baseLayout = AppsLayoutState(
            dockOrder = listOf("com.a.one", "com.b.two"),
            pinnedPackages = listOf("com.a.one"),
            hiddenPackages = setOf("com.hid.secret")
        )
        // 1. applyDockOp("move") MUST reject visiblePkgs containing hidden packages (hidden/dockOrder disjointness)
        checkEq(
            "[BUG-013] move rejects visiblePkgs containing hidden package",
            null,
            AppOrdering.applyDockOp(baseLayout, "move", "com.b.two", "down", listOf("com.a.one", "com.b.two", "com.hid.secret"))
        )
        // 2. applyDockOp("move") MUST reject blank, newline, C0/C1/BiDi, and invalid strings in visiblePkgs
        val badVisibleLists = listOf(
            listOf("com.a.one", "com.b.two", ""),
            listOf("com.a.one", "com.b.two", "   "),
            listOf("com.a.one", "com.b.two", "com.c.three\n"),
            listOf("com.a.one", "com.b.two", "com.c.three\u0000"),
            listOf("com.a.one", "com.b.two", "com.c.three\u0085"),
            listOf("com.a.one", "com.b.two", "com.c.three\u2028"),
            listOf("com.a.one", "com.b.two", "com.c.three\u202E"),
            listOf("com.a.one", "com.b.two", "../evil"),
            listOf("com.a.one", "com.b.two", "nodot"),
            listOf("com.a.one", "com.b.two", " com.c.three ")
        )
        for ((idx, badVis) in badVisibleLists.withIndex()) {
            checkEq("[BUG-013] move rejects invalid visiblePkgs #$idx", null, AppOrdering.applyDockOp(baseLayout, "move", "com.b.two", "down", badVis))
        }
        // 3. applyDockOp("move") MUST reject visiblePkgs.size > 512 and accept exact 512
        val vis513 = (1..513).map { "com.app.v$it" }
        checkEq("[BUG-013] move rejects 513 visiblePkgs (> MAX_LAYOUT_ITEMS)", null, AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.app.v2", "up", vis513))
        val vis512 = (1..512).map { "com.app.v$it" }
        val moved512 = AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.app.v2", "up", vis512)
        check("[BUG-013] move accepts valid 512 visiblePkgs", moved512 != null && moved512.dockOrder.size == 512 && moved512.dockOrder[0] == "com.app.v2")

        // 4. applyDockOp("pin") MUST deduplicate pinnedPackages before checking MAX_LAYOUT_ITEMS=512
        val dupPinned512 = (1..511).map { "com.app.p$it" } + listOf("com.app.p1")
        val dupLayout = AppsLayoutState(pinnedPackages = dupPinned512)
        val pinned512th = AppOrdering.applyDockOp(dupLayout, "pin", "com.app.p512", "", emptyList())
        check("[BUG-013] pin deduplicates before 512 cap check (511 unique + 1 dup allows 512th)", pinned512th != null && pinned512th.pinnedPackages.size == 512 && "com.app.p512" in pinned512th.pinnedPackages, "got=${pinned512th?.pinnedPackages?.size}")

        // 5. applyDockOp("pin") and togglePinnedPackage MUST reject SELF_PACKAGE
        for (selfPkg in listOf("com.will.ambienthome", "COM.WILL.AMBIENTHOME", " com.will.ambienthome ")) {
            checkEq("[BUG-013] applyDockOp('pin') rejects SELF_PACKAGE '$selfPkg'", null, AppOrdering.applyDockOp(baseLayout, "pin", selfPkg, "", listOf("com.a.one")))
            checkEq("[BUG-013] togglePinnedPackage rejects SELF_PACKAGE '$selfPkg'", listOf("com.a.one"), AppOrdering.togglePinnedPackage(listOf("com.a.one"), selfPkg))
        }

        // 6. C1 / LS / PS / BiDi controls MUST be rejected across applyDockOp and togglePinnedPackage
        val unicodeControls = listOf('\u0080', '\u0085', '\u009F', '\u2028', '\u2029', '\u202A', '\u202E', '\u2066', '\u2069')
        for (ctl in unicodeControls) {
            val badPkg = "com.bad.${ctl}app"
            for (op in listOf("pin", "unpin", "hide", "unhide")) {
                checkEq("[BUG-013] applyDockOp('$op') rejects U+${ctl.code.toString(16)}", null, AppOrdering.applyDockOp(baseLayout, op, badPkg, "", listOf("com.a.one")))
            }
            checkEq("[BUG-013] togglePinnedPackage rejects U+${ctl.code.toString(16)}", listOf("com.a.one"), AppOrdering.togglePinnedPackage(listOf("com.a.one"), badPkg))
        }
    }

    private fun testCc7Bug014MulticastMacSot() {
        val multicastMacs = listOf(
            "01:00:5E:00:00:01",
            "33:33:00:00:00:01",
            "01:23:45:67:89:AB",
            "01-23-45-67-89-ab",
            "0123456789AB",
            "11:22:33:44:55:66",
            "FF:00:00:00:00:01",
            "03:AA:BB:CC:DD:EE",
            "FD:12:34:56:78:9A"
        )
        for (m in multicastMacs) {
            checkEq("[BUG-014] CustomShortcuts.normalizeMac rejects multicast '$m'", null, CustomShortcuts.normalizeMac(m))
            checkEq("[BUG-014] CustomShortcuts.isValidMac false for multicast '$m'", false, CustomShortcuts.isValidMac(m))
            checkEq("[BUG-014] WolTarget.isConfigured false for multicast '$m'", false, WolTarget(mac = m).isConfigured)
        }
        val forbiddenCtrlMacs = listOf(
            "\u2028",
            "\u2029",
            "\u2028AA:BB:CC:DD:EE:FF",
            "AA:BB:CC:DD:EE:FF\u2029",
            "\u202EAA:BB:CC:DD:EE:FF",
            "AA:BB:CC:DD:EE:FF\u0085",
            "\u2066AA:BB:CC:DD:EE:FF"
        )
        for (bad in forbiddenCtrlMacs) {
            checkEq("[BUG-014] CustomShortcuts.normalizeMac rejects Unicode ctrl", null, CustomShortcuts.normalizeMac(bad))
        }
        // Verify AppLifecyclePolicy.classifyWolInput inherits SSOT multicast rejection without false Save
        val policyCls = try { Class.forName("com.will.ambienthome.AppLifecyclePolicyKt") } catch (_: Throwable) { null }
        val classifyM = policyCls?.declaredMethods?.firstOrNull { it.name == "classifyWolInput" && it.parameterCount == 2 }?.apply { isAccessible = true }
        if (classifyM != null) {
            val res1 = classifyM.invoke(null, "01:00:5E:00:00:01", "AA:BB:CC:DD:EE:FF")
            val res2 = classifyM.invoke(null, "33:33:00:00:00:01", "AA:BB:CC:DD:EE:FF")
            checkEq("[BUG-014] classifyWolInput rejects IPv4 multicast MAC", "Invalid", res1?.javaClass?.simpleName)
            checkEq("[BUG-014] classifyWolInput rejects IPv6 multicast MAC", "Invalid", res2?.javaClass?.simpleName)
        }
        // Valid unicast MACs remain accepted
        for ((raw, exp) in listOf(
            "00:11:22:33:44:55" to "00:11:22:33:44:55",
            "02-23-45-67-89-aB" to "02:23:45:67:89:AB",
            "aa:bb:cc:dd:ee:ff" to "AA:BB:CC:DD:EE:FF",
            "fedcba987654" to "FE:DC:BA:98:76:54"
        )) {
            checkEq("[BUG-014] valid unicast '$raw' accepted", exp, CustomShortcuts.normalizeMac(raw))
            checkEq("[BUG-014] WolTarget.isConfigured true for unicast '$raw'", true, WolTarget(mac = raw).isConfigured)
        }
    }

    private fun testCc7Proto008WolMulticastProtocolParity() {
        // RFC 9542 §2.1: Exhaustive check across all 256 first-octet values (I/G bit = LSB of octet 0)
        var all256Ok = true
        var failDetail = ""
        for (b0 in 0..255) {
            val mac = "%02X:11:22:33:44:55".format(Locale.US, b0)
            val isMulticast = (b0 and 0x01) != 0
            val norm = CustomShortcuts.normalizeMac(mac)
            val valid = CustomShortcuts.isValidMac(mac)
            val pkt = CustomShortcuts.buildMagicPacket(mac)
            val configured = WolTarget(mac = mac).isConfigured
            if (isMulticast) {
                if (norm != null || valid || pkt != null || configured) {
                    all256Ok = false
                    failDetail = "multicast octet=0x%02X accepted (norm=$norm valid=$valid pkt=${pkt != null} cfg=$configured)".format(Locale.US, b0)
                    break
                }
            } else {
                if (norm != mac || !valid || pkt == null || pkt.size != 102 || !configured) {
                    all256Ok = false
                    failDetail = "unicast octet=0x%02X rejected (norm=$norm valid=$valid pkt=${pkt?.size} cfg=$configured)".format(Locale.US, b0)
                    break
                }
            }
        }
        check("[PROTO-008] RFC 9542 §2.1 exhaustive 256 first-octet I/G unicast/multicast parity", all256Ok, failDetail)
        // Explicit IEEE 802.3 golden vectors
        for (mcast in listOf("01:00:5E:00:00:01", "01:00:5E:7F:FF:FF", "33:33:00:00:00:01", "33:33:FF:12:34:56", "01:80:C2:00:00:00", "01:80:C2:00:00:0E")) {
            checkEq("[PROTO-008] golden multicast '$mcast' -> null MagicPacket", null, CustomShortcuts.buildMagicPacket(mcast))
        }
        for (ucast in listOf("02:00:00:00:00:01", "00:1A:2B:3C:4D:5E")) {
            checkEq("[PROTO-008] golden unicast '$ucast' -> 102B MagicPacket", 102, CustomShortcuts.buildMagicPacket(ucast)?.size)
        }
    }

    private fun testCc7Bug075BackupCodecWolMacBroadcastAndWarnings() {
        val base = LauncherState(
            layout = AppsLayoutState(dockOrder = listOf("com.orig.a"), pinnedPackages = listOf("com.orig.a")),
            features = FeatureState(
                bootAutoLaunch = BootAutoLaunchConfig(true, "org.orig.boot"),
                wol = WolTarget("OrigPC", "AA:BB:CC:DD:EE:FF", "192.168.1.255")
            )
        )
        // 1. Present non-String wol.mac MUST fail closed (return null), matching invalid String MACs
        for ((lbl, rawJson) in listOf(
            "int mac" to """{"schemaVersion":3,"wol":{"mac":12345}}""",
            "bool mac" to """{"schemaVersion":3,"wol":{"mac":true}}""",
            "null mac" to """{"schemaVersion":3,"wol":{"mac":null}}""",
            "array mac" to """{"schemaVersion":3,"wol":{"mac":["AA:BB:CC:DD:EE:FF"]}}""",
            "object mac" to """{"schemaVersion":3,"wol":{"mac":{"v":"AA:BB:CC:DD:EE:FF"}}}"""
        )) {
            val root = MiniJson.parseObject(rawJson)!!
            checkEq("[BUG-075] decodeParsed fails closed on $lbl", null, BackupSchemaCodec.decodeParsed(root, base))
            val warns = BackupSchemaCodec.collectImportWarningsParsed(root)
            check("[BUG-075] collectImportWarningsParsed flags wol.mac on $lbl ($warns)", "wol.mac" in warns)
        }
        // Valid MAC, absent MAC, and blank MAC still work as documented
        val absentMac = BackupSchemaCodec.decodeParsed(MiniJson.parseObject("""{"schemaVersion":3,"wol":{"name":"Desk"}}""")!!, base)
        checkEq("[BUG-075] absent wol.mac preserves base.mac", "AA:BB:CC:DD:EE:FF", absentMac?.features?.wol?.mac)
        val clearedMac = BackupSchemaCodec.decodeParsed(MiniJson.parseObject("""{"schemaVersion":3,"wol":{"mac":"   "}}""")!!, base)
        checkEq("[BUG-075] blank wol.mac clears MAC", "", clearedMac?.features?.wol?.mac)

        // 2. Malformed wol.broadcastIp strings and non-Strings behave consistently (sanitize to 255.255.255.255 + warn; absent preserves base)
        val badBcastStr = MiniJson.parseObject("""{"schemaVersion":3,"wol":{"broadcastIp":"8.8.8.8"}}""")!!
        val badBcastInt = MiniJson.parseObject("""{"schemaVersion":3,"wol":{"broadcastIp":12345}}""")!!
        val badBcastArr = MiniJson.parseObject("""{"schemaVersion":3,"wol":{"broadcastIp":["10.0.0.255"]}}""")!!
        val decStr = BackupSchemaCodec.decodeParsed(badBcastStr, base)
        val decInt = BackupSchemaCodec.decodeParsed(badBcastInt, base)
        val decArr = BackupSchemaCodec.decodeParsed(badBcastArr, base)
        checkEq("[BUG-075] absent broadcastIp preserves base", "192.168.1.255", absentMac?.features?.wol?.broadcastIp)
        checkEq("[BUG-075] malformed broadcastIp string sanitizes to 255.255.255.255", WolTarget.DEFAULT_BROADCAST, decStr?.features?.wol?.broadcastIp)
        checkEq("[BUG-075] non-String int broadcastIp sanitizes to 255.255.255.255 consistently", WolTarget.DEFAULT_BROADCAST, decInt?.features?.wol?.broadcastIp)
        checkEq("[BUG-075] non-String array broadcastIp sanitizes to 255.255.255.255 consistently", WolTarget.DEFAULT_BROADCAST, decArr?.features?.wol?.broadcastIp)
        checkEq("[BUG-075] malformed broadcastIp string equals non-String fallback", decStr?.features?.wol?.broadcastIp, decInt?.features?.wol?.broadcastIp)
        val resetBcast = BackupSchemaCodec.decodeParsed(MiniJson.parseObject("""{"schemaVersion":3,"wol":{"broadcastIp":""}}""")!!, base)
        checkEq("[BUG-075] empty broadcastIp resets to default 255.255.255.255", WolTarget.DEFAULT_BROADCAST, resetBcast?.features?.wol?.broadcastIp)

        // 3. collectImportWarningsParsed emits warnings for corrupt layout, bootAutoLaunch, and wol fields
        val corruptSections = MiniJson.parseObject(
            """{
              "schemaVersion": 3,
              "layout": {"pinnedPackages": "not-list", "dockOrder": 42, "hiddenPackages": {}},
              "bootAutoLaunch": {"enabled": "yes", "packageName": 999},
              "wol": {"name": 42, "broadcastIp": 12345}
            }"""
        )!!
        val wCorrupt = BackupSchemaCodec.collectImportWarningsParsed(corruptSections)
        for (expectedWarn in listOf(
            "layout.pinnedPackages", "layout.dockOrder", "layout.hiddenPackages",
            "bootAutoLaunch.enabled", "bootAutoLaunch.packageName",
            "wol.name", "wol.broadcastIp"
        )) {
            check("[BUG-075] warnings contain '$expectedWarn' (got=$wCorrupt)", expectedWarn in wCorrupt)
        }

        // Invalid string bootAutoLaunch.packageName and corrupt list entries emit warnings
        val badBootAndList = MiniJson.parseObject(
            """{
              "schemaVersion": 3,
              "layout": {"pinnedPackages": ["com.a.one", 123], "dockOrder": ["../evil"], "hiddenPackages": ["com.will.ambienthome"]},
              "bootAutoLaunch": {"enabled": true, "packageName": "not valid!!"}
            }"""
        )!!
        val wBadEntries = BackupSchemaCodec.collectImportWarningsParsed(badBootAndList)
        for (expectedWarn in listOf("layout.pinnedPackages", "layout.dockOrder", "layout.hiddenPackages", "bootAutoLaunch.packageName")) {
            check("[BUG-075] corrupt list/boot entries warn '$expectedWarn' (got=$wBadEntries)", expectedWarn in wBadEntries)
        }
        val selfBootRoot = MiniJson.parseObject("""{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":"COM.WILL.AMBIENTHOME"}}""")!!
        check("[BUG-075] self-package bootAutoLaunch warns bootAutoLaunch.packageName", "bootAutoLaunch.packageName" in BackupSchemaCodec.collectImportWarningsParsed(selfBootRoot))

        // Clean encoded backup MUST produce 0 warnings
        val cleanRoot = MiniJson.parseObject(BackupSchemaCodec.encode(base))!!
        checkEq("[BUG-075] clean encoded backup emits 0 warnings", emptyList<String>(), BackupSchemaCodec.collectImportWarningsParsed(cleanRoot))
    }

    private fun testCc7Bug076BackupCodecSelfPackageStrip() {
        val rawSelfJson = """{
          "schemaVersion": 3,
          "layout": {
            "pinnedPackages": ["com.will.ambienthome", "COM.WILL.AMBIENTHOME", " com.will.ambienthome ", "com.a.one", "com.will.ambienthome.shortcut.wol"],
            "dockOrder": ["COM.WILL.AMBIENTHOME", "com.a.one", "com.will.ambienthome"],
            "hiddenPackages": ["com.will.ambienthome", "COM.WILL.AMBIENTHOME", "com.h.two"]
          }
        }"""
        val decoded = BackupSchemaCodec.decodeParsed(MiniJson.parseObject(rawSelfJson)!!, LauncherState())
        check("[BUG-076] decodeParsed succeeds while stripping SELF_PACKAGE", decoded != null)
        if (decoded != null) {
            checkEq("[BUG-076] decodeLayout strips SELF_PACKAGE (case-insensitive) from pinnedPackages", listOf("com.a.one", "com.will.ambienthome.shortcut.wol"), decoded.layout.pinnedPackages)
            checkEq("[BUG-076] decodeLayout strips SELF_PACKAGE (case-insensitive) from dockOrder", listOf("com.a.one"), decoded.layout.dockOrder)
            checkEq("[BUG-076] decodeLayout strips SELF_PACKAGE from hiddenPackages", setOf("com.h.two"), decoded.layout.hiddenPackages)
        }

        // Dirty fallback base with SELF_PACKAGE MUST also be stripped when partial layout omits pinned/dock
        val dirtyBase = LauncherState(
            layout = AppsLayoutState(
                dockOrder = listOf("com.will.ambienthome", "com.b.two"),
                pinnedPackages = listOf("COM.WILL.AMBIENTHOME", "com.b.two"),
                hiddenPackages = setOf("com.will.ambienthome")
            )
        )
        val partialDec = BackupSchemaCodec.decodeParsed(MiniJson.parseObject("""{"schemaVersion":3,"layout":{"hiddenPackages":["com.h.three"]}}""")!!, dirtyBase)
        checkEq("[BUG-076] partial decodeLayout strips SELF_PACKAGE from fallback pinnedPackages", listOf("com.b.two"), partialDec?.layout?.pinnedPackages)
        checkEq("[BUG-076] partial decodeLayout strips SELF_PACKAGE from fallback dockOrder", listOf("com.b.two"), partialDec?.layout?.dockOrder)

        // mergeRestoredState strips SELF_PACKAGE (case-insensitive & padded) from pinnedPackages, dockOrder, hiddenPackages
        val dirtyRestored = LauncherState(
            layout = AppsLayoutState(
                dockOrder = listOf("com.will.ambienthome", "COM.WILL.AMBIENTHOME", " com.will.ambienthome ", "com.a.one"),
                pinnedPackages = listOf("COM.WILL.AMBIENTHOME", "com.will.ambienthome", "com.a.one"),
                hiddenPackages = setOf("com.will.ambienthome", "com.h.one")
            )
        )
        val merged = BackupSchemaCodec.mergeRestoredState(dirtyRestored, LauncherState())
        checkEq("[BUG-076] mergeRestoredState strips SELF_PACKAGE from pinnedPackages", listOf("com.a.one"), merged.layout.pinnedPackages)
        checkEq("[BUG-076] mergeRestoredState strips SELF_PACKAGE from dockOrder", listOf("com.a.one"), merged.layout.dockOrder)
        checkEq("[BUG-076] mergeRestoredState strips SELF_PACKAGE from hiddenPackages", setOf("com.h.one"), merged.layout.hiddenPackages)

        // sanitizePackageList maxItems<=0 boundary
        checkEq("[BUG-076] sanitizePackageList(maxItems=0) empty", emptyList<String>(), BackupSchemaCodec.sanitizePackageList(listOf("com.a.one"), maxItems = 0))
        checkEq("[BUG-076] sanitizePackageList(maxItems=-5) empty", emptyList<String>(), BackupSchemaCodec.sanitizePackageList(listOf("com.a.one"), maxItems = -5))

        // AppOrdering.applyDockOp("move") & isValidVisibleMoveList MUST reject SELF_PACKAGE (case-insensitive)
        checkEq(
            "[BUG-076] applyDockOp('move') rejects com.will.ambienthome target",
            null,
            AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.will.ambienthome", "down", listOf("com.will.ambienthome", "com.a.one"))
        )
        checkEq(
            "[BUG-076] applyDockOp('move') rejects COM.WILL.AMBIENTHOME target",
            null,
            AppOrdering.applyDockOp(AppsLayoutState(), "move", "COM.WILL.AMBIENTHOME", "down", listOf("COM.WILL.AMBIENTHOME", "com.a.one"))
        )
        checkEq(
            "[BUG-076] applyDockOp('move') rejects padded self target",
            null,
            AppOrdering.applyDockOp(AppsLayoutState(), "move", " com.will.ambienthome ", "down", listOf("com.will.ambienthome", "com.a.one"))
        )
        checkEq(
            "[BUG-076] applyDockOp('move') rejects COM.WILL.AMBIENTHOME in visiblePkgs",
            null,
            AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.a.one", "down", listOf("com.a.one", "com.b.two", "COM.WILL.AMBIENTHOME"))
        )
        checkEq(
            "[BUG-076] applyDockOp('move') rejects com.will.ambienthome in visiblePkgs",
            null,
            AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.a.one", "down", listOf("com.a.one", "com.b.two", "com.will.ambienthome"))
        )
        val pinnedSelfLayout = AppsLayoutState(pinnedPackages = listOf("com.will.ambienthome", "com.a.one"))
        checkEq(
            "[BUG-076] pinned com.will.ambienthome cannot be moved into dockOrder/pinnedPackages",
            null,
            AppOrdering.applyDockOp(pinnedSelfLayout, "move", "com.will.ambienthome", "down", listOf("com.will.ambienthome", "com.a.one"))
        )
        checkEq(
            "[BUG-076] moving peer with pinned com.will.ambienthome in visiblePkgs rejected",
            null,
            AppOrdering.applyDockOp(pinnedSelfLayout, "move", "com.a.one", "up", listOf("com.will.ambienthome", "com.a.one"))
        )
        val cleanMoveWithDirtyPinned = AppOrdering.applyDockOp(
            AppsLayoutState(pinnedPackages = listOf("COM.WILL.AMBIENTHOME", "com.a.one", "com.b.two")),
            "move", "com.a.one", "down", listOf("com.a.one", "com.b.two")
        )
        check(
            "[BUG-076] move strips offscreen SELF_PACKAGE from pinnedPackages",
            cleanMoveWithDirtyPinned != null &&
                cleanMoveWithDirtyPinned.pinnedPackages == listOf("com.b.two", "com.a.one") &&
                cleanMoveWithDirtyPinned.dockOrder == listOf("com.b.two", "com.a.one"),
            "got=$cleanMoveWithDirtyPinned"
        )
        for (op in listOf("pin", "unpin", "hide", "unhide")) {
            for (selfPkg in listOf("com.will.ambienthome", "COM.WILL.AMBIENTHOME", " com.will.ambienthome ")) {
                checkEq("[BUG-076] applyDockOp('$op') rejects SELF_PACKAGE '$selfPkg'", null, AppOrdering.applyDockOp(pinnedSelfLayout, op, selfPkg, "", listOf("com.a.one")))
            }
        }
        val wolMove = AppOrdering.applyDockOp(AppsLayoutState(), "move", "com.will.ambienthome.shortcut.wol", "down", listOf("com.will.ambienthome.shortcut.wol", "com.a.one"))
        checkEq("[BUG-076] virtual WOL shortcut still moves normally", listOf("com.a.one", "com.will.ambienthome.shortcut.wol"), wolMove?.dockOrder)
    }

    private fun testCc7Sec038SanitizeTextLinearCombiningMarks() {
        // Warm up Normalizer, sanitizeAndTruncateText & BackupSchemaCodec classloading/JIT on benign short input
        repeat(5) { sanitizeAndTruncateText("Москва и\u0306 a\u0302\u0301", 64) }
        repeat(3) { BackupSchemaCodec.decodeParsed(MiniJson.parseObject("""{"schemaVersion":3,"wol":{"name":"PC","mac":"","broadcastIp":"255.255.255.255"},"weather":{"cityName":"M","latitude":55.0,"longitude":37.0}}""")!!, LauncherState()) }

        // Legitimate NFC composition, combining marks, and Int.MAX_VALUE cap guard preserved
        checkEq("[SEC-038] NFD Russian short-i composes to NFC", "й", sanitizeAndTruncateText("и\u0306", 16))
        checkEq("[SEC-038] NFD Vietnamese stacked marks compose to NFC", "ấ", sanitizeAndTruncateText("a\u0302\u0301", 16))
        checkEq("[SEC-038] NFD at exact 32-char boundary preserves composed char", "А".repeat(31) + "й", sanitizeAndTruncateText("А".repeat(31) + "и\u0306", 32))
        val maxValRes = try { sanitizeAndTruncateText("hello", Int.MAX_VALUE) } catch (t: Throwable) { "THREW:${t.javaClass.simpleName}" }
        checkEq("[SEC-038] sanitizeAndTruncateText(Int.MAX_VALUE) does not overflow StringBuilder", "hello", maxValRes)
        val nearMaxRes = try { sanitizeAndTruncateText("hello", Int.MAX_VALUE - 5) } catch (t: Throwable) { "THREW:${t.javaClass.simpleName}" }
        checkEq("[SEC-038] sanitizeAndTruncateText(Int.MAX_VALUE-5) does not overflow", "hello", nearMaxRes)

        // Adversarial O(N^2) Normalizer DoS payload: alternating CCC=230 (\u0300) + CCC=220 (\u0323) -> 40,000+ combining marks!
        val marks40k = "a" + "\u0300\u0323".repeat(20_000)
        val t0 = System.nanoTime()
        val res40k = sanitizeAndTruncateText(marks40k, 32)
        val ms40k = (System.nanoTime() - t0) / 1_000_000L
        check("[SEC-038] 40k combining-mark sanitizeAndTruncateText completes in <10ms (got ${ms40k}ms)", ms40k < 10L, "ms=$ms40k")
        check("[SEC-038] 40k combining-mark output length bounded <= 32 (got ${res40k.length})", res40k.length <= 32)

        val marks60k = "\u0300\u0323".repeat(25_000)
        val t1 = System.nanoTime()
        val res60k = sanitizeAndTruncateText(marks60k, 64)
        val ms60k = (System.nanoTime() - t1) / 1_000_000L
        check("[SEC-038] 50k pure combining-mark sanitizeAndTruncateText completes in <10ms (got ${ms60k}ms)", ms60k < 10L, "ms=$ms60k")
        check("[SEC-038] 50k pure combining-mark output bounded <= 64 (got ${res60k.length})", res60k.length <= 64)

        // Full BackupSchemaCodec.decodeParsed on ~180 KiB hostile wol.name + weather.cityName completes in <10ms
        val backupJson = MiniJson.stringify(
            mapOf(
                "schemaVersion" to 3,
                "wol" to mapOf("name" to marks40k, "mac" to "", "broadcastIp" to "255.255.255.255"),
                "weather" to mapOf("cityName" to ("M" + "\u0300\u0323".repeat(15_000)), "latitude" to 55.75, "longitude" to 37.61)
            )
        )
        check("[SEC-038] hostile backup fits <= 256 KiB", backupJson.toByteArray(Charsets.UTF_8).size <= 262_144)
        val parsedRoot = MiniJson.parseObject(backupJson)!!
        val t2 = System.nanoTime()
        val decoded = BackupSchemaCodec.decodeParsed(parsedRoot, LauncherState())
        val decodeMs = (System.nanoTime() - t2) / 1_000_000L
        check("[SEC-038] hostile 160-256 KiB backup decodeParsed completes in <10ms (got ${decodeMs}ms)", decodeMs < 10L, "ms=$decodeMs")
        check("[SEC-038] hostile backup decoded cleanly without OOM/ANR", decoded != null && decoded.features.wol.name.length <= 32 && decoded.features.weather.cityName.length <= 64)
    }

    private fun testCc7Bug074TogglePinnedPackageSsot() {
        val base = listOf("com.a.one")
        val layout = AppsLayoutState(pinnedPackages = base)
        val invalidPkgs = listOf(
            "nodot",
            "../evil",
            "123.456",
            "com.app.foo;id",
            "com." + "a".repeat(500),
            "\u2000com.example.app\u2000",
            "com.example.app\u00A0",
            "\tcom.example.app",
            "com.will.ambienthome",
            "COM.WILL.AMBIENTHOME",
            " com.will.ambienthome ",
            "com.bad.\u202Eapp",
            ""
        )
        for (bad in invalidPkgs) {
            checkEq("[BUG-074] applyDockOp('pin') rejects '$bad'", null, AppOrdering.applyDockOp(layout, "pin", bad, "", emptyList()))
            checkEq("[BUG-074] togglePinnedPackage rejects '$bad' identically to Web", base, AppOrdering.togglePinnedPackage(base, bad))
        }

        // ASCII space trimming matches applyDockOp('pin') & BackupSchemaCodec.sanitizePackageName
        val webTrim = AppOrdering.applyDockOp(layout, "pin", " com.b.two ", "", emptyList())?.pinnedPackages
        val tvTrim = AppOrdering.togglePinnedPackage(base, " com.b.two ")
        checkEq("[BUG-074] ASCII space trimmed valid pkg matches Web", listOf("com.a.one", "com.b.two"), tvTrim)
        checkEq("[BUG-074] TV == Web SSOT on padded valid pkg", webTrim, tvTrim)

        // Base list sanitization strips corrupt/self entries BEFORE MAX_LAYOUT_ITEMS=512 check
        val dirtyBase = listOf("com.will.ambienthome", "COM.WILL.AMBIENTHOME", "nodot", "../evil", "com.a.one", "com.a.one", "\u2000com.bad.ws")
        checkEq("[BUG-074] togglePinnedPackage sanitizes corrupt/self base entries on pin", listOf("com.a.one", "com.b.two"), AppOrdering.togglePinnedPackage(dirtyBase, "com.b.two"))
        checkEq("[BUG-074] togglePinnedPackage sanitizes corrupt/self base entries on rejected pkg", listOf("com.a.one"), AppOrdering.togglePinnedPackage(dirtyBase, "nodot"))

        val valid511PlusDirty = (1..511).map { "com.app.p$it" } + listOf("com.will.ambienthome", "nodot", "../evil", "com.app.p1")
        val after512 = AppOrdering.togglePinnedPackage(valid511PlusDirty, "com.app.p512")
        check("[BUG-074] base sanitization before MAX_LAYOUT_ITEMS allows 512th valid pkg (size=${after512.size})", after512.size == 512 && "com.app.p512" in after512 && "com.will.ambienthome" !in after512)
        val after513 = AppOrdering.togglePinnedPackage(after512, "com.app.p513")
        checkEq("[BUG-074] 513th valid pkg capped at MAX_LAYOUT_ITEMS=512", 512, after513.size)
        check("[BUG-074] unpin works cleanly at cap", "com.app.p1" !in AppOrdering.togglePinnedPackage(after512, "com.app.p1"))

        // Virtual WOL shortcut remains valid and toggleable
        checkEq("[BUG-074] virtual WOL shortcut allowed", listOf("com.a.one", CustomShortcuts.WOL_PACKAGE), AppOrdering.togglePinnedPackage(base, CustomShortcuts.WOL_PACKAGE))
    }

    private fun testCc7Sec037UnicodeBidiSanitizationAndBootTrigger() {
        fun hasBadUnicode(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                val c = ch.code
                if (c < 0x20 || c == 0x7F || c in 0x80..0x9F || c == 0x2028 || c == 0x2029 || c in 0x202A..0x202E || c in 0x2066..0x2069) return true
                if (ch.isHighSurrogate()) {
                    if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                    i += 2
                } else if (ch.isLowSurrogate()) {
                    return true
                } else {
                    i++
                }
            }
            return false
        }

        // 1. SystemStatus.cleanSsid: BiDi/C1/LS/PS/lone-surrogate stripping prior to sentinel checks + length cap
        checkEq("[SEC-037] cleanSsid BiDi RLO cannot bypass <unknown ssid>", "", SystemStatus.cleanSsid("\"\u202E<unknown ssid>\""))
        checkEq("[SEC-037] cleanSsid C1 NEL cannot bypass 0x", "", SystemStatus.cleanSsid("\"\u00850x\""))
        checkEq("[SEC-037] cleanSsid LS/PS cannot bypass <unknown ssid>", "", SystemStatus.cleanSsid("\"\u2028<unknown\u2029 ssid>\""))
        checkEq("[SEC-037] cleanSsid strips lone high surrogate", "WiFi", SystemStatus.cleanSsid("\"\uD800WiFi\""))
        checkEq("[SEC-037] cleanSsid strips outer lone surrogate around sentinel", "", SystemStatus.cleanSsid("\uD800\"<unknown ssid>\"\uDC00"))
        val longHostileSsid = SystemStatus.cleanSsid("\"\u202E\u0085\u2028\u2066\uD800" + "A".repeat(200) + "\"")
        check("[SEC-037] cleanSsid strips forbidden/BiDi/surrogates and caps <=64 (len=${longHostileSsid.length})", longHostileSsid.length in 1..64 && !hasBadUnicode(longHostileSsid) && !longHostileSsid.startsWith("\""))
        checkEq("[SEC-037] cleanSsid preserves valid emoji SSID", "\uD83D\uDE00WiFi", SystemStatus.cleanSsid("\"\uD83D\uDE00WiFi\""))

        // 2. DiagnosticsSnapshot.formatHardwareLine: BiDi/C1/surrogate stripping prior to '?' sentinel + length cap
        val bidiQuestionGov = DiagnosticsSnapshot(null, 0L, 0L, 0L, "\u202E?", 0, 0, SystemStatus()).formatHardwareLine()
        check("[SEC-037] formatHardwareLine BiDi RLO cannot bypass '?' sentinel ($bidiQuestionGov)", !bidiQuestionGov.contains("CPU") && !hasBadUnicode(bidiQuestionGov))
        val hostileGov = DiagnosticsSnapshot(null, 0L, 0L, 0L, "\u202E\u0085\u2028\u2069\uD800" + "g".repeat(500), 1200, 0, SystemStatus()).formatHardwareLine()
        check("[SEC-037] formatHardwareLine strips forbidden/BiDi/surrogates & caps cpuGov ($hostileGov)", hostileGov.length < 80 && !hasBadUnicode(hostileGov))

        // 3. BootAutoLaunch.bannerText: BiDi/C1/LS/PS/surrogate stripping + grapheme-safe length cap
        val hostileBanner = BootAutoLaunch.bannerText("\u202E\u0085\u2028\u2029\u2066\uD800" + "A".repeat(2000), 3, false)
        check("[SEC-037] bannerText strips forbidden/BiDi/surrogates & caps length (len=${hostileBanner.length})", hostileBanner.length < 160 && !hasBadUnicode(hostileBanner))
        val onlyBidiBanner = BootAutoLaunch.bannerText("\u202E\u0085\u2028\uDC00\uD800", 2, true)
        check("[SEC-037] bannerText pure BiDi/lone-surrogates falls back to приложение ($onlyBidiBanner)", onlyBidiBanner.contains("приложение") && !hasBadUnicode(onlyBidiBanner))

        // 4. BootAutoLaunch.shouldTrigger validates packageName and bootId
        val okCfg = BootAutoLaunchConfig(enabled = true, packageName = "org.smarttube.stable", lastHandledBootId = "boot-1")
        checkEq("[SEC-037] shouldTrigger rejects SELF+DEL", false, BootAutoLaunch.shouldTrigger("boot-2", okCfg.copy(packageName = "com.will.ambienthome\u007F")))
        checkEq("[SEC-037] shouldTrigger rejects SELF+RLO", false, BootAutoLaunch.shouldTrigger("boot-2", okCfg.copy(packageName = "\u202Ecom.will.ambienthome")))
        checkEq("[SEC-037] shouldTrigger rejects invalid packageName 'nodot'", false, BootAutoLaunch.shouldTrigger("boot-2", okCfg.copy(packageName = "nodot")))
        checkEq("[SEC-037] shouldTrigger rejects traversal packageName", false, BootAutoLaunch.shouldTrigger("boot-2", okCfg.copy(packageName = "../evil")))
        checkEq("[SEC-037] shouldTrigger rejects DEL bootId", false, BootAutoLaunch.shouldTrigger("\u007F", okCfg))
        checkEq("[SEC-037] shouldTrigger rejects RLO bootId", false, BootAutoLaunch.shouldTrigger("\u202Eboot-2", okCfg))
        checkEq("[SEC-037] shouldTrigger rejects NUL bootId", false, BootAutoLaunch.shouldTrigger("boot-2\u0000", okCfg))
        checkEq("[SEC-037] shouldTrigger rejects embedded newline bootId", false, BootAutoLaunch.shouldTrigger("boot\n2", okCfg))
        checkEq("[SEC-037] shouldTrigger rejects lone surrogate bootId", false, BootAutoLaunch.shouldTrigger("boot-\uD800", okCfg))
        checkEq("[SEC-037] shouldTrigger rejects oversized bootId", false, BootAutoLaunch.shouldTrigger("b".repeat(200), okCfg))
        checkEq("[SEC-037] shouldTrigger still accepts valid UUID + pkg", true, BootAutoLaunch.shouldTrigger("550e8400-e29b-41d4-a716-446655440000\n", okCfg))
    }

    private fun testCc7Sec039CustomShortcutsLanOnlyBroadcast() {
        // Direct unit tests for normalizeLanBroadcastIpOrNull (valid LAN + limited broadcast + empty)
        checkEq("[SEC-039] normalizeLanBroadcastIpOrNull('') -> 255.255.255.255", "255.255.255.255", CustomShortcuts.normalizeLanBroadcastIpOrNull(""))
        checkEq("[SEC-039] normalizeLanBroadcastIpOrNull('   ') -> 255.255.255.255", "255.255.255.255", CustomShortcuts.normalizeLanBroadcastIpOrNull("   "))
        for (okIp in listOf("255.255.255.255", "192.168.1.255", "10.0.0.255", "172.16.0.255", "172.31.255.255", "169.254.255.255", " 192.168.0.255 ")) {
            val exp = okIp.trim()
            checkEq("[SEC-039] normalizeLanBroadcastIpOrNull accepts LAN '$okIp'", exp, CustomShortcuts.normalizeLanBroadcastIpOrNull(okIp))
            checkEq("[SEC-039] normalizeBroadcastIp accepts LAN '$okIp'", exp, CustomShortcuts.normalizeBroadcastIp(okIp))
            checkEq("[SEC-039] normalizeLanBroadcastIp accepts LAN '$okIp'", exp, CustomShortcuts.normalizeLanBroadcastIp(okIp))
        }

        // Rejected ranges across ALL public WoL IPv4 helpers: 0/8, WAN, loopback, multicast 224/4, reserved 240/4, CGNAT, base network-zero IDs
        val rejectedIps = listOf(
            "0.0.0.0", "0.0.0.1", "0.1.2.3",
            "1.0.0.255", "8.8.8.8", "1.1.1.1", "100.64.0.255", "192.0.2.255",
            "127.0.0.1", "127.255.255.255",
            "224.0.0.1", "239.255.255.250",
            "240.0.0.1", "254.0.0.1", "255.255.255.254",
            "10.0.0.0", "172.16.0.0", "192.168.0.0", "169.254.0.0"
        )
        for (bad in rejectedIps) {
            checkEq("[SEC-039] normalizeLanBroadcastIpOrNull rejects '$bad'", null, CustomShortcuts.normalizeLanBroadcastIpOrNull(bad))
            checkEq("[SEC-039] normalizeBroadcastIp rejects '$bad' -> default", CustomShortcuts.DEFAULT_BROADCAST, CustomShortcuts.normalizeBroadcastIp(bad))
            checkEq("[SEC-039] normalizeLanBroadcastIp rejects '$bad' -> default", CustomShortcuts.DEFAULT_BROADCAST, CustomShortcuts.normalizeLanBroadcastIp(bad))
            checkEq("[SEC-039] deriveSubnetBroadcast rejects '$bad'", null, CustomShortcuts.deriveSubnetBroadcast(bad))
        }

        // deriveSubnetBroadcast accepts valid LAN host IPs only
        checkEq("[SEC-039] deriveSubnetBroadcast 192.168.1.42 -> 192.168.1.255", "192.168.1.255", CustomShortcuts.deriveSubnetBroadcast("192.168.1.42"))
        checkEq("[SEC-039] deriveSubnetBroadcast 10.1.2.3 -> 10.1.2.255", "10.1.2.255", CustomShortcuts.deriveSubnetBroadcast("10.1.2.3"))
        checkEq("[SEC-039] deriveSubnetBroadcast 172.20.5.9 -> 172.20.5.255", "172.20.5.255", CustomShortcuts.deriveSubnetBroadcast("172.20.5.9"))
        checkEq("[SEC-039] deriveSubnetBroadcast 169.254.4.5 -> 169.254.4.255", "169.254.4.255", CustomShortcuts.deriveSubnetBroadcast("169.254.4.5"))
    }

    private fun resolveRepoFile(relFromLauncher: String, relFromRepo: String = "launcher/$relFromLauncher"): File? =
        listOf(File(relFromLauncher), File(relFromRepo), File("../$relFromRepo")).firstOrNull { it.isFile }

    private fun testCc7R2Bug052DecodeBootNoBasePackageLeak() {
        val base = LauncherState(
            features = FeatureState(
                bootAutoLaunch = BootAutoLaunchConfig(
                    enabled = false,
                    packageName = "org.smarttube.stable",
                    lastHandledBootId = "boot-1"
                )
            )
        )
        val badValues = listOf<Any?>(
            null,
            12345,
            true,
            listOf("org.smarttube.stable"),
            mapOf("pkg" to "org.smarttube.stable"),
            "",
            "   ",
            "not valid!!",
            "../evil",
            "COM.WILL.AMBIENTHOME"
        )
        for (bad in badValues) {
            val root = mapOf(
                "schemaVersion" to 3,
                "bootAutoLaunch" to mapOf("enabled" to true, "packageName" to bad)
            )
            val dec = BackupSchemaCodec.decodeParsed(root, base)
            check("[BUG-052] decodeParsed non-null for bad boot pkg=$bad", dec != null)
            checkEq("[BUG-052] present bad boot pkg=$bad clears packageName", "", dec?.features?.bootAutoLaunch?.packageName)
            checkEq("[BUG-052] present bad boot pkg=$bad forces enabled=false", false, dec?.features?.bootAutoLaunch?.enabled)
        }

        // Omitted packageName MUST re-validate dirty base.packageName
        for (dirtyPkg in listOf("COM.WILL.AMBIENTHOME", "not valid!!", "", "  ")) {
            val dirtyBase = LauncherState(
                features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(false, dirtyPkg, "boot-1"))
            )
            val decDirty = BackupSchemaCodec.decodeParsed(
                mapOf("schemaVersion" to 3, "bootAutoLaunch" to mapOf("enabled" to true)),
                dirtyBase
            )
            checkEq("[BUG-052] omitted pkg with dirty base '$dirtyPkg' clears packageName", "", decDirty?.features?.bootAutoLaunch?.packageName)
            checkEq("[BUG-052] omitted pkg with dirty base '$dirtyPkg' forces enabled=false", false, decDirty?.features?.bootAutoLaunch?.enabled)
        }

        // Valid omitted packageName with clean base still enables properly
        val okOmitted = BackupSchemaCodec.decodeParsed(
            mapOf("schemaVersion" to 3, "bootAutoLaunch" to mapOf("enabled" to true)),
            base
        )
        checkEq("[BUG-052] omitted pkg with clean base preserves org.smarttube.stable", "org.smarttube.stable", okOmitted?.features?.bootAutoLaunch?.packageName)
        checkEq("[BUG-052] omitted pkg with clean base enables cleanly", true, okOmitted?.features?.bootAutoLaunch?.enabled)
    }

    private fun testCc7R2Bug128LayoutCapAfterSelfAndHiddenFilter() {
        val valid512 = (1..512).map { "com.app.p$it" }
        val prefixed = listOf("com.will.ambienthome", "COM.WILL.AMBIENTHOME", "com.hidden.h1") + valid512
        val hiddenRaw = listOf("com.will.ambienthome", "com.hidden.h1") + (1..511).map { "com.hidden.x$it" }
        val root = mapOf(
            "schemaVersion" to 3,
            "layout" to mapOf(
                "pinnedPackages" to prefixed,
                "dockOrder" to prefixed,
                "hiddenPackages" to hiddenRaw
            )
        )
        val dec = BackupSchemaCodec.decodeParsed(root, LauncherState())
        check("[BUG-128] decodeParsed succeeds on 512 valid packages preceded by SELF/hidden", dec != null)
        checkEq("[BUG-128] decodeLayout retains all 512 valid pinned packages (including p512)", 512, dec?.layout?.pinnedPackages?.size)
        checkEq("[BUG-128] decodeLayout retains com.app.p512 in pinnedPackages", "com.app.p512", dec?.layout?.pinnedPackages?.lastOrNull())
        checkEq("[BUG-128] decodeLayout retains all 512 valid dockOrder packages", 512, dec?.layout?.dockOrder?.size)
        checkEq("[BUG-128] decodeLayout retains com.app.p512 in dockOrder", "com.app.p512", dec?.layout?.dockOrder?.lastOrNull())
        checkEq("[BUG-128] decodeLayout retains 512 valid hiddenPackages after SELF strip", 512, dec?.layout?.hiddenPackages?.size)

        val unmerged = LauncherState(
            layout = AppsLayoutState(
                dockOrder = prefixed,
                pinnedPackages = prefixed,
                hiddenPackages = setOf("com.will.ambienthome", "com.hidden.h1")
            )
        )
        val merged = BackupSchemaCodec.mergeRestoredState(unmerged, LauncherState())
        checkEq("[BUG-128] mergeRestoredState retains all 512 valid pinnedPackages", 512, merged.layout.pinnedPackages.size)
        checkEq("[BUG-128] mergeRestoredState retains all 512 valid dockOrder packages", 512, merged.layout.dockOrder.size)
    }

    private fun testCc7R2Bug130SanitizeTextUnicodeLeadingSpaces() {
        checkEq("[BUG-130] 300 ideographic spaces + Moscow preserved", "Moscow", sanitizeAndTruncateText("\u3000".repeat(300) + "Moscow", 64))
        checkEq("[BUG-130] 250 ideographic spaces + 60 As not truncated", "A".repeat(60), sanitizeAndTruncateText("\u3000".repeat(250) + "A".repeat(60), 64))
        checkEq("[BUG-130] 160 EM spaces + DeskPC preserved", "DeskPC", sanitizeAndTruncateText("\u2003".repeat(160) + "DeskPC", 32))
        checkEq("[BUG-130] mixed ASCII + NBSP + ideographic spaces trimmed symmetrically", "Кинозал", sanitizeAndTruncateText(" \u00A0\u2003\u3000".repeat(80) + "Кинозал\u3000", 32))
        val t0 = System.nanoTime()
        val hugePad = sanitizeAndTruncateText("\u3000".repeat(50_000) + "Tail", 32)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        check("[BUG-130] bounded scan ceiling on 50k Unicode spaces completes in <25ms (got ${elapsedMs}ms, len=${hugePad.length})", elapsedMs < 25L && hugePad.length <= 32)
    }

    private fun testCc7R2Bug131BackupEncodeNormalizationRoundTrip() {
        val dirtySamples = listOf(
            LauncherState(
                appearance = AppearanceState(wallpaperIntervalMin = -99, dimPercent = 999, ambientTimeoutMin = 9999),
                layout = AppsLayoutState(
                    dockOrder = listOf("com.will.ambienthome", "bad pkg!", "com.good.one", "com.hidden.two"),
                    pinnedPackages = listOf("COM.WILL.AMBIENTHOME", "com.good.one", "../evil"),
                    hiddenPackages = setOf("com.will.ambienthome", "com.hidden.two", "123.bad")
                ),
                features = FeatureState(
                    night = NightConfig(NightMode.ON, startHour = 99, endHour = -4, nightDimPercent = 5),
                    weather = WeatherConfig("\u202E\u0007", 55.75, 37.61),
                    bootAutoLaunch = BootAutoLaunchConfig(true, "COM.WILL.AMBIENTHOME", "boot-x"),
                    wol = WolTarget("\u202E\u0000", "NOT-A-MAC", "8.8.8.8"),
                    webRemote = WebRemoteConfig(true, 80, "123456")
                )
            ),
            LauncherState(
                features = FeatureState(
                    bootAutoLaunch = BootAutoLaunchConfig(true, "invalid_no_dot", ""),
                    wol = WolTarget("   ", "00:00:00:00:00:00", "127.0.0.1")
                )
            )
        )
        for ((idx, dirty) in dirtySamples.withIndex()) {
            val encoded = BackupSchemaCodec.encode(dirty)
            val parsed = MiniJson.parseObject(encoded)
            check("[BUG-131] sample #$idx encode produces valid JSON object", parsed != null)
            if (parsed != null) {
                val dec = BackupSchemaCodec.decodeParsed(parsed, LauncherState())
                val warns = BackupSchemaCodec.collectImportWarningsParsed(parsed)
                check("[BUG-131] sample #$idx decodeParsed(encode(dirty)) != null", dec != null)
                checkEq("[BUG-131] sample #$idx collectImportWarningsParsed(encode(dirty)) == empty", emptyList<String>(), warns)
            }
        }
    }

    private fun testCc7R2Bug004MergeRestoredStateStampsBootId() {
        val merge3 = BackupSchemaCodec::class.java.declaredMethods.firstOrNull {
            it.name == "mergeRestoredState" && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[BUG-004] BackupSchemaCodec exposes 3-arg mergeRestoredState(restored, cur, currentBootId)", merge3 != null)
        if (merge3 == null) return

        val curDisabled = LauncherState(
            features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(enabled = false, packageName = "", lastHandledBootId = ""))
        )
        val restoredEnabled = LauncherState(
            features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.smarttube.stable", lastHandledBootId = ""))
        )
        val merged1 = merge3.invoke(BackupSchemaCodec, restoredEnabled, curDisabled, "550e8400-e29b-41d4-a716-446655440000\n") as LauncherState
        checkEq("[BUG-004] enabling bootAutoLaunch stamps sanitized current boot_id", "550e8400-e29b-41d4-a716-446655440000", merged1.features.bootAutoLaunch.lastHandledBootId)
        checkEq("[BUG-004] stamped bootAutoLaunch does NOT hijack current boot", false,
            BootAutoLaunch.shouldTrigger("550e8400-e29b-41d4-a716-446655440000", merged1.features.bootAutoLaunch))
        checkEq("[BUG-004] stamped bootAutoLaunch DOES trigger on next actual reboot", true,
            BootAutoLaunch.shouldTrigger("660e8400-e29b-41d4-a716-446655440001", merged1.features.bootAutoLaunch))

        // Changing target package while already enabled ALSO stamps current boot_id
        val curOtherPkg = LauncherState(
            features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "com.old.player", lastHandledBootId = "old-boot-0"))
        )
        val merged2 = merge3.invoke(BackupSchemaCodec, restoredEnabled, curOtherPkg, "boot-current-9") as LauncherState
        checkEq("[BUG-004] changing target package stamps current boot_id", "boot-current-9", merged2.features.bootAutoLaunch.lastHandledBootId)

        // Keeping bootAutoLaunch disabled preserves cur.lastHandledBootId
        val restoredDisabled = LauncherState(
            features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(enabled = false, packageName = "org.smarttube.stable"))
        )
        val curWithBoot = curDisabled.copy(features = curDisabled.features.copy(bootAutoLaunch = BootAutoLaunchConfig(false, "", "prev-boot-7")))
        val merged3 = merge3.invoke(BackupSchemaCodec, restoredDisabled, curWithBoot, "boot-current-9") as LauncherState
        checkEq("[BUG-004] disabled bootAutoLaunch preserves cur.lastHandledBootId", "prev-boot-7", merged3.features.bootAutoLaunch.lastHandledBootId)
    }

    private fun testCc7R2Bug060RemoteEventHdmiWakeSignal() {
        checkEq("[BUG-060] RemoteEvent preserves exact 6 enum constants for exhaustive when compatibility", 6, RemoteEvent.entries.size)
        val comp = RemoteEvent.Companion
        val markM = comp::class.java.declaredMethods.firstOrNull { it.name == "markHdmiWakeEvent" && it.parameterCount == 0 }?.apply { isAccessible = true }
        val consumeM = comp::class.java.declaredMethods.firstOrNull { it.name == "consumePendingHdmiWake" && it.parameterCount == 0 }?.apply { isAccessible = true }
        val hasM = comp::class.java.declaredMethods.firstOrNull { it.name == "hasPendingHdmiWake" && it.parameterCount == 0 }?.apply { isAccessible = true }
        check("[BUG-060] RemoteEvent.Companion exposes markHdmiWakeEvent/consumePendingHdmiWake/hasPendingHdmiWake",
            markM != null && consumeM != null && hasM != null)
        if (markM == null || consumeM == null || hasM == null) return

        consumeM.invoke(comp) // reset
        checkEq("[BUG-060] initially hasPendingHdmiWake == false", false, hasM.invoke(comp))
        val ev = markM.invoke(comp)
        checkEq("[BUG-060] markHdmiWakeEvent returns RemoteEvent.STATE_CHANGED", RemoteEvent.STATE_CHANGED, ev)
        checkEq("[BUG-060] after markHdmiWakeEvent hasPendingHdmiWake == true", true, hasM.invoke(comp))
        checkEq("[BUG-060] first consumePendingHdmiWake == true", true, consumeM.invoke(comp))
        checkEq("[BUG-060] second consumePendingHdmiWake == false (single-consume atomic latch)", false, consumeM.invoke(comp))
    }

    private fun testCc7R2UxQw03BackupDiffStatesAndWarnings() {
        val diffM = BackupSchemaCodec::class.java.declaredMethods.firstOrNull {
            it.name == "diffStates" && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[UX-QW-03] BackupSchemaCodec exposes diffStates(current, candidate, skippedWarnings)", diffM != null)
        if (diffM == null) return

        val secretPin = "739184"
        val cur = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 22),
            features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = secretPin))
        )
        val sameReport = diffM.invoke(BackupSchemaCodec, cur, cur, emptyList<String>())!!
        val hasChangesProp = sameReport::class.java.getMethod("getHasChanges")
        checkEq("[UX-QW-03] identical states report hasChanges == false", false, hasChangesProp.invoke(sameReport))

        val cand = cur.copy(
            appearance = cur.appearance.copy(homeMode = HomeMode.GRID, dimPercent = 50),
            features = cur.features.copy(webRemote = WebRemoteConfig(enabled = false, port = 9100, pin = "111222"))
        )
        val rep = diffM.invoke(BackupSchemaCodec, cur, cand, listOf("wol.mac"))!!
        val changes = rep::class.java.getMethod("getChanges").invoke(rep) as List<*>
        val warnings = rep::class.java.getMethod("getWarnings").invoke(rep) as List<*>
        val disablesWr = rep::class.java.getMethod("getDisablesWebRemote").invoke(rep) as Boolean
        val portChanged = rep::class.java.getMethod("getWebRemotePortChanged").invoke(rep) as Boolean
        val formattedLines = changes.map { ch ->
            ch!!::class.java.getMethod("formatLine").invoke(ch) as String
        }
        val joined = (formattedLines + warnings.map { it.toString() }).joinToString("\n")
        checkEq("[UX-QW-03] changed state reports hasChanges == true", true, hasChangesProp.invoke(rep))
        check("[UX-QW-03] diff contains Док -> Сетка ($formattedLines)", formattedLines.any { it.contains("Док") && it.contains("Сетка") })
        check("[UX-QW-03] diff contains 22% -> 50% ($formattedLines)", formattedLines.any { it.contains("22%") && it.contains("50%") })
        checkEq("[UX-QW-03] disablesWebRemote == true", true, disablesWr)
        checkEq("[UX-QW-03] webRemotePortChanged == true", true, portChanged)
        check("[UX-QW-03] warnings mention Web Remote disable & port & skipped MAC ($warnings)",
            warnings.size >= 3 && joined.contains("8765") && joined.contains("9100") && joined.contains("MAC"))
        check("[UX-QW-03] diff report NEVER leaks Web Remote PIN", !joined.contains(secretPin) && !joined.contains("111222"))

        // Same-count layout reorder, same-count package swap, and homonym city coordinate changes MUST report hasChanges == true
        val curLayout = LauncherState(
            layout = AppsLayoutState(
                dockOrder = listOf("com.app.alpha", "com.app.beta"),
                pinnedPackages = listOf("com.app.one", "com.app.two"),
                hiddenPackages = setOf("com.hide.a", "com.hide.b")
            ),
            features = FeatureState(weather = WeatherConfig("Springfield", 39.7817, -89.6501))
        )
        val reorderedDock = curLayout.copy(layout = curLayout.layout.copy(dockOrder = listOf("com.app.beta", "com.app.alpha")))
        val repReorder = diffM.invoke(BackupSchemaCodec, curLayout, reorderedDock, emptyList<String>())!!
        checkEq("[UX-QW-03] same-count dockOrder reorder reports hasChanges == true", true, hasChangesProp.invoke(repReorder))

        val swappedSameCount = curLayout.copy(
            layout = curLayout.layout.copy(
                pinnedPackages = listOf("com.app.one", "com.app.three"),
                hiddenPackages = setOf("com.hide.a", "com.hide.c")
            )
        )
        val repSwap = diffM.invoke(BackupSchemaCodec, curLayout, swappedSameCount, emptyList<String>())!!
        val swapChanges = repSwap::class.java.getMethod("getChanges").invoke(repSwap) as List<*>
        checkEq("[UX-QW-03] same-count pinned/hidden swap reports 2 changes", 2, swapChanges.size)

        val homonymCoords = curLayout.copy(features = curLayout.features.copy(weather = WeatherConfig("Springfield", 37.2090, -93.2923)))
        val repCoords = diffM.invoke(BackupSchemaCodec, curLayout, homonymCoords, emptyList<String>())!!
        checkEq("[UX-QW-03] homonym city coordinate change reports hasChanges == true", true, hasChangesProp.invoke(repCoords))
    }

    private fun testCc7R2UxQw04LocalizedBackupLabels() {
        val secM = BackupSchemaCodec::class.java.declaredMethods.firstOrNull { it.name == "localizeSectionKey" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val warnM = BackupSchemaCodec::class.java.declaredMethods.firstOrNull { it.name == "localizeWarningPath" && it.parameterCount == 1 }?.apply { isAccessible = true }
        check("[UX-QW-04] BackupSchemaCodec exposes localizeSectionKey and localizeWarningPath", secM != null && warnM != null)
        if (secM == null || warnM == null) return

        val sections = listOf("appearance", "layout", "night", "sleep", "weather", "bootAutoLaunch", "wol", "webRemote")
        val secLabels = sections.map { k -> k to (secM.invoke(BackupSchemaCodec, k) as String) }
        for ((k, lbl) in secLabels) {
            check("[UX-QW-04] section '$k' localized to Cyrillic ('$lbl')", lbl != k && lbl.any { it in '\u0400'..'\u04FF' })
        }
        checkEq("[UX-QW-04] all 8 section labels are distinct", 8, secLabels.map { it.second }.toSet().size)

        val dotPaths = listOf(
            "appearance.homeMode", "appearance.wallpaperSource", "appearance.clockStyle",
            "appearance.wallpaperIntervalMin", "appearance.dimPercent", "appearance.ambientTimeoutMin",
            "appearance.showClock", "appearance.wallpaperLocked", "appearance.dockPinnedOnly",
            "layout.pinnedPackages", "layout.dockOrder", "layout.hiddenPackages",
            "night.mode", "night.startHour", "night.endHour", "night.nightDimPercent",
            "sleep.hdmiOff",
            "bootAutoLaunch.enabled", "bootAutoLaunch.packageName",
            "wol.name", "wol.mac", "wol.broadcastIp",
            "webRemote.enabled", "webRemote.port"
        )
        val pathLabels = dotPaths.map { p -> p to (warnM.invoke(BackupSchemaCodec, p) as String) }
        for ((p, lbl) in pathLabels) {
            check("[UX-QW-04] warning dot-path '$p' localized to Cyrillic ('$lbl')", lbl != p && !lbl.contains('.') && lbl.any { it in '\u0400'..'\u04FF' })
        }
        checkEq("[UX-QW-04] all 24 warning dot-path labels are distinct", dotPaths.size, pathLabels.map { it.second }.toSet().size)

        // Wire compatibility: collectImportWarningsParsed MUST still emit raw English dot-paths
        val wireWarnings = BackupSchemaCodec.collectImportWarningsParsed(
            mapOf("schemaVersion" to 3, "appearance" to mapOf("homeMode" to "INVALID"), "wol" to mapOf("mac" to 123))
        )
        checkEq("[UX-QW-04] wire warnings stay raw English dot-paths", listOf("appearance.homeMode", "wol.mac"), wireWarnings)
    }

    private fun testCc7R2Proto001AndBug055ProtectedPackagesAndUid() {
        val expected27 = setOf(
            "android", "system", "com.android.systemui", "com.will.ambienthome",
            "com.android.bluetooth", "com.android.shell",
            "com.android.networkstack", "com.android.networkstack.tethering",
            "com.google.android.networkstack", "com.google.android.networkstack.tethering",
            "com.android.providers.settings", "com.android.wifi.resources",
            "com.android.keychain", "com.android.bootfix",
            "com.android.changeled", "com.example.changeled",
            "com.android.inputmethod.latin", "com.android.tv.settings",
            "com.android.settings", "com.rockchip.settings",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
            "com.android.phone", "com.android.providers.telephony", "com.android.providers.media.module"
        )
        checkEq("[PROTO-001][BUG-055] expected SSOT set has 27 packages", 27, expected27.size)

        val rbClass = com.will.ambienthome.data.RootBridgeClient::class.java
        val rbInst = com.will.ambienthome.data.RootBridgeClient
        for (pkg in expected27) {
            checkEq("[PROTO-001][BUG-055] canForceStop('$pkg') == false", false, rbInst.canForceStop(pkg))
            checkEq("[PROTO-001][BUG-055] canForceStop('${pkg.uppercase(Locale.ROOT)}') == false", false, rbInst.canForceStop(pkg.uppercase(Locale.ROOT)))
            checkEq("[PROTO-001][BUG-055] sendForceStopToDir('$pkg') == forbidden_package", "forbidden_package",
                rbInst.sendForceStopToDir(null, pkg).error)
        }
        checkEq("[PROTO-001] regular user package org.smarttube.stable allowed", true, rbInst.canForceStop("org.smarttube.stable"))

        // Cross-file SSOT parity against exported ambient_remote_bridge.sh (+ monorepo tv_remote_bridge.sh when present)
        val exportedBridgeSh = resolveRepoFile("extras/root-bridge/ambient_remote_bridge.sh")
        val monorepoBridgeSh = resolveRepoFile("../tv-cleanup/device/tv_remote_bridge.sh", "tv-cleanup/device/tv_remote_bridge.sh")
        val inMonorepo = File("../tv-cleanup").isDirectory || File("tv-cleanup").isDirectory
        check("[PROTO-001][BUG-055] bridge daemon script located for SSOT check",
            exportedBridgeSh != null && (!inMonorepo || monorepoBridgeSh != null))
        if (exportedBridgeSh != null) {
            val forceStopRe = Regex("""case "\${'$'}_dc_pkg_lc" in\s+([a-z0-9.|_]+)\)""")
            val daemonSet = forceStopRe.find(exportedBridgeSh.readText(Charsets.UTF_8))?.groupValues?.get(1)?.split('|')?.toSet().orEmpty()
            val monorepoSet = monorepoBridgeSh?.let { forceStopRe.find(it.readText(Charsets.UTF_8))?.groupValues?.get(1)?.split('|')?.toSet().orEmpty() }
            val effectiveDaemonSet = when {
                daemonSet != expected27 -> daemonSet
                monorepoSet != null && monorepoSet != expected27 -> monorepoSet
                else -> daemonSet
            }
            checkEq("[PROTO-001][BUG-055] bridge daemon FORCESTOP list matches 27-package SSOT", expected27, effectiveDaemonSet)
            val propField = rbClass.declaredFields.firstOrNull { it.name == "PROTECTED_PACKAGES" }?.apply { isAccessible = true }
            val ktSet = propField?.get(rbInst) as? Set<*>
            checkEq("[PROTO-001][BUG-055] RootBridgeClient.PROTECTED_PACKAGES == bridge daemon 27-package SSOT", effectiveDaemonSet, ktSet)
        }

        // Privileged UID (< 10000 per Android multi-user 100000 range) blocking
        val uidCheckM = rbClass.declaredMethods.firstOrNull { it.name == "isAllowedForceStopPackage" && it.parameterCount == 2 }?.apply { isAccessible = true }
        val sendUidM = rbClass.declaredMethods.firstOrNull { it.name.startsWith("sendForceStopToDir") && it.parameterCount == 3 }?.apply { isAccessible = true }
        check("[PROTO-001] RootBridgeClient exposes UID-aware isAllowedForceStopPackage & sendForceStopToDir",
            uidCheckM != null && sendUidM != null)
        if (uidCheckM != null && sendUidM != null) {
            for (privUid in intArrayOf(0, 1000, 1001, 2000, 9999, 101000)) {
                checkEq("[PROTO-001] privileged uid=$privUid blocked by isAllowedForceStopPackage", false,
                    uidCheckM.invoke(rbInst, "com.vendor.privservice", privUid))
                val res = sendUidM.invoke(rbInst, null, "com.vendor.privservice", privUid) as com.will.ambienthome.data.RootBridgeClient.BridgeResult
                checkEq("[PROTO-001] privileged uid=$privUid rejected with forbidden_package", "forbidden_package", res.error)
            }
            for (appUid in intArrayOf(10000, 10145, 110145)) {
                checkEq("[PROTO-001] normal app uid=$appUid allowed", true,
                    uidCheckM.invoke(rbInst, "org.smarttube.stable", appUid))
            }
        }
    }

    private fun testCc7R2Sec044WallpaperFilenameRejectsKelvinSign() {
        checkEq("[SEC-044] reject Kelvin sign U+212A stem '\\u212A.png'", null, WebRemoteProtocol.sanitizeWallpaperFilename("\u212A.png"))
        checkEq("[SEC-044] reject embedded Kelvin sign 'wall\\u212A.jpg'", null, WebRemoteProtocol.sanitizeWallpaperFilename("wall\u212A.jpg"))
        checkEq("[SEC-044] reject Latin long-s U+017F 'wall\\u017F.webp'", null, WebRemoteProtocol.sanitizeWallpaperFilename("wall\u017F.webp"))
        checkEq("[SEC-044] accept valid uppercase ASCII 'Wall_1-K.PNG'", "Wall_1-K.png", WebRemoteProtocol.sanitizeWallpaperFilename("Wall_1-K.PNG"))
        checkEq("[SEC-044] accept valid uppercase ASCII 'PHOTO_1.JPG'", "PHOTO_1.jpg", WebRemoteProtocol.sanitizeWallpaperFilename("PHOTO_1.JPG"))
    }

    private fun testCc7R2Proto014HttpHostRejectsNonCanonicalIpv4AndNumericTld() {
        val badHosts = listOf(
            "0x7f.0.0.1", "127.0.0.0x1", "0x7f.1", "0x7f000001", "0X7F000001",
            "2130706433", "0177.0.0.1", "127.0.0.01", "example.123", "sub.domain.999",
            "127.0.0.1.", "192.168.1.50.:8765"
        )
        for (h in badHosts) {
            checkEq("[PROTO-014] isValidHttpHostSyntax rejects '$h'", false, WebRemoteProtocol.isValidHttpHostSyntax(h))
            checkEq("[PROTO-014] validateOpenUrl rejects 'http://$h/test'", null, WebRemoteProtocol.validateOpenUrl("http://$h/test").first)
        }
        val goodHosts = listOf("127.0.0.1", "192.168.1.50", "192.168.1.50:8765", "[::1]:8765", "localhost", "example.com", "tv.box.local.")
        for (h in goodHosts) {
            checkEq("[PROTO-014] isValidHttpHostSyntax accepts '$h'", true, WebRemoteProtocol.isValidHttpHostSyntax(h))
            check("[PROTO-014] validateOpenUrl accepts 'https://$h/path'", WebRemoteProtocol.validateOpenUrl("https://$h/path").first != null)
        }
    }

    private fun testCc7R2Math008Rfc1123LongYearClamp() {
        val posWrapEpoch = 135_536_078_582_899_200L // previously wrapped mod 2^32 to year ~2026!
        val negWrapEpoch = -135_536_075_872_099_200L
        val fmtPos = WebRemoteProtocol.formatRfc1123Utc(posWrapEpoch)
        val fmtNeg = WebRemoteProtocol.formatRfc1123Utc(negWrapEpoch)
        val fmtMax = WebRemoteProtocol.formatRfc1123Utc(Long.MAX_VALUE)
        val fmtMin = WebRemoteProtocol.formatRfc1123Utc(Long.MIN_VALUE)
        check("[MATH-008] extreme positive epoch clamps to year 9999 (got '$fmtPos')", fmtPos.contains(" 9999 "))
        check("[MATH-008] extreme negative epoch clamps to year 0000 (got '$fmtNeg')", fmtNeg.contains(" 0000 "))
        check("[MATH-008] Long.MAX_VALUE clamps to year 9999 (got '$fmtMax')", fmtMax.contains(" 9999 "))
        check("[MATH-008] Long.MIN_VALUE clamps to year 0000 (got '$fmtMin')", fmtMin.contains(" 0000 "))
        checkEq("[MATH-008] Unix epoch 0 unchanged", "Thu, 01 Jan 1970 00:00:00 GMT", WebRemoteProtocol.formatRfc1123Utc(0L))
    }

    private fun testCc7R2Proto017TransferEncodingTokenGrammar() {
        checkEq("[PROTO-017] 'bad/token, chunked' -> 400", 400, RemoteApiHelpers.classifyTransferEncoding(listOf("bad/token, chunked"), false, false))
        checkEq("[PROTO-017] '\"gzip\", chunked' -> 400", 400, RemoteApiHelpers.classifyTransferEncoding(listOf("\"gzip\", chunked"), false, false))
        checkEq("[PROTO-017] 'gzip=1, chunked' -> 400", 400, RemoteApiHelpers.classifyTransferEncoding(listOf("gzip=1, chunked"), false, false))
        checkEq("[PROTO-017] 'gzip(1), chunked' -> 400", 400, RemoteApiHelpers.classifyTransferEncoding(listOf("gzip(1), chunked"), false, false))
        checkEq("[PROTO-017] valid unsupported 'gzip, chunked' -> 501", 501, RemoteApiHelpers.classifyTransferEncoding(listOf("gzip, chunked"), false, false))
        checkEq("[PROTO-017] valid 'chunked' -> 1", 1, RemoteApiHelpers.classifyTransferEncoding(listOf("chunked"), false, false))
    }

    private fun testCc7R2Sec007BridgeResolverAncestorSymlinkAndJunction() {
        val tmpRoot = java.nio.file.Files.createTempDirectory("cc7_sec007_").toFile()
        val prevHook = WebRemoteProtocol.isSymlinkPath
        var junctionDir: File? = null
        try {
            val ancestor = File(tmpRoot, "anc").apply { mkdirs() }
            val bridgeDir = File(ancestor, "files").apply { mkdirs() }

            // 1. Symlink ancestor directory MUST cause preparePasteAck & prepareScreenshotFiles to return null
            val ancestorPath = ancestor.toPath().toAbsolutePath().normalize()
            WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == ancestorPath }
            checkEq("[SEC-007] symlink ancestor rejected by preparePasteAck", null,
                RemoteApiHelpers.preparePasteAck(bridgeDir, "paste_ack.json"))
            checkEq("[SEC-007] symlink ancestor rejected by prepareScreenshotFiles", null,
                RemoteApiHelpers.prepareScreenshotFiles(bridgeDir, "shot.png", "shot.err"))
            WebRemoteProtocol.isSymlinkPath = prevHook

            // 2. '..' traversal segment in dir path MUST be rejected
            val dotDotDir = File(bridgeDir, "../files")
            checkEq("[SEC-007] '..' segment in dir rejected by preparePasteAck", null,
                RemoteApiHelpers.preparePasteAck(dotDotDir, "paste_ack.json"))

            // 3. Windows NTFS directory junction (isDirectory && isOther, Files.isSymbolicLink == false) rejected
            if (System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")) {
                val targetDir = File(tmpRoot, "real_target").apply { mkdirs() }
                val junc = File(tmpRoot, "junc_dir")
                val proc = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junc.absolutePath, targetDir.absolutePath)
                    .redirectErrorStream(true).start()
                proc.inputStream.readBytes()
                if (proc.waitFor() == 0 && junc.exists()) {
                    junctionDir = junc
                    val subUnderJunc = File(junc, "sub").apply { mkdirs() }
                    checkEq("[SEC-007] NTFS junction dir rejected by preparePasteAck", null,
                        RemoteApiHelpers.preparePasteAck(junc, "paste_ack.json"))
                    checkEq("[SEC-007] child under NTFS junction ancestor rejected by preparePasteAck", null,
                        RemoteApiHelpers.preparePasteAck(subUnderJunc, "paste_ack.json"))
                    checkEq("[SEC-007] child under NTFS junction ancestor rejected by prepareScreenshotFiles", null,
                        RemoteApiHelpers.prepareScreenshotFiles(subUnderJunc, "shot.png", "shot.err"))

                    // Legitimate OS symlink/junction root MUST be accepted when trustedRoot is anchored at osRoot or filesDir,
                    // including end-to-end awaitPasteAck and 1-arg readScreenshotError, while still blocking inner junctions!
                    val prep3 = RemoteApiHelpers::class.java.declaredMethods.firstOrNull { it.name == "preparePasteAck" && it.parameterCount == 3 }?.apply { isAccessible = true }
                    val shot4 = RemoteApiHelpers::class.java.declaredMethods.firstOrNull { it.name == "prepareScreenshotFiles" && it.parameterCount == 4 }?.apply { isAccessible = true }
                    check("[SEC-007] preparePasteAck & prepareScreenshotFiles expose trustedRoot overloads", prep3 != null && shot4 != null)
                    if (prep3 != null && shot4 != null) {
                        val anchoredAtOsRoot = prep3.invoke(RemoteApiHelpers, subUnderJunc, "paste_ack.json", junc.toPath()) as? RemoteApiHelpers.PasteAckPrep
                        val shotAtOsRoot = shot4.invoke(RemoteApiHelpers, subUnderJunc, "shot.png", "shot.err", junc.toPath()) as? RemoteApiHelpers.ScreenshotPrep
                        check("[SEC-007] trustedRoot at OS junction root accepts child filesDir preparePasteAck", anchoredAtOsRoot != null)
                        check("[SEC-007] trustedRoot at OS junction root accepts child filesDir prepareScreenshotFiles", shotAtOsRoot != null)

                        val anchoredAtFiles = prep3.invoke(RemoteApiHelpers, subUnderJunc, "paste_ack.json", subUnderJunc.toPath()) as? RemoteApiHelpers.PasteAckPrep
                        val shotAtFiles = shot4.invoke(RemoteApiHelpers, subUnderJunc, "shot.png", "shot.err", subUnderJunc.toPath()) as? RemoteApiHelpers.ScreenshotPrep
                        check("[SEC-007] trustedRoot at filesDir under OS junction accepts preparePasteAck & prepareScreenshotFiles",
                            anchoredAtFiles != null && shotAtFiles != null)
                        if (anchoredAtFiles != null && shotAtFiles != null) {
                            File(subUnderJunc, "paste_ack.json").writeText("""{"ok":true,"rc":0,"seq":7,"ack":"cafe1234"}""", Charsets.UTF_8)
                            val clk1 = java.util.concurrent.atomic.AtomicLong(0L)
                            val ackOut = RemoteApiHelpers.awaitPasteAck(
                                anchoredAtFiles, "cafe1234", 100L, 10L, java.util.concurrent.atomic.AtomicBoolean(false), { clk1.addAndGet(25L) }, { true }
                            )
                            checkEq("[SEC-007] awaitPasteAck under anchored OS junction -> ACK_OK",
                                RemoteApiHelpers.PasteAckOutcome.ACK_OK, ackOut)
                            shotAtFiles.errFile.writeText("""{"ok":false,"error":"screencap_timeout"}""", Charsets.UTF_8)
                            val err2 = RemoteApiHelpers::class.java.declaredMethods.firstOrNull { it.name == "readScreenshotError" && it.parameterCount == 2 }?.apply { isAccessible = true }
                            val trVal = shotAtFiles.javaClass.declaredMethods.firstOrNull { it.name == "getTrustedRoot" }?.invoke(shotAtFiles)
                            checkEq("[SEC-007] anchored readScreenshotError under OS junction -> screenshot_timeout",
                                "screenshot_timeout", err2?.invoke(RemoteApiHelpers, shotAtFiles.errFile, trVal))

                            // Swapping filesDir itself to symlink mid-awaitPasteAck even when trustedRoot == filesDir MUST fail!
                            val subNorm = subUnderJunc.toPath().toAbsolutePath().normalize()
                            WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == subNorm }
                            val clk2 = java.util.concurrent.atomic.AtomicLong(0L)
                            val swapOut = RemoteApiHelpers.awaitPasteAck(
                                anchoredAtFiles, "cafe1234", 100L, 10L, java.util.concurrent.atomic.AtomicBoolean(false), { clk2.addAndGet(25L) }, { true }
                            )
                            WebRemoteProtocol.isSymlinkPath = prevHook
                            checkEq("[SEC-007] filesDir swapped to symlink mid-awaitPasteAck with trustedRoot=filesDir -> ACK_FAILED",
                                RemoteApiHelpers.PasteAckOutcome.ACK_FAILED, swapOut)
                        }
                    }
                }
            }

            // 4. Swapping parent dir to symlink mid-awaitPasteAck MUST return ACK_FAILED
            val cleanDir = File(tmpRoot, "clean_bridge").apply { mkdirs() }
            val prep = RemoteApiHelpers.preparePasteAck(cleanDir, "paste_ack.json")
            check("[SEC-007] clean regular dir accepted by preparePasteAck", prep != null)
            if (prep != null) {
                File(cleanDir, "paste_ack.json").writeText("""{"ok":true,"rc":0,"seq":1,"ack":"deadbeef"}""", Charsets.UTF_8)
                val cleanDirNorm = cleanDir.toPath().toAbsolutePath().normalize()
                WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == cleanDirNorm }
                val outcome = RemoteApiHelpers.awaitPasteAck(
                    prep, "deadbeef", 100L, 10L, java.util.concurrent.atomic.AtomicBoolean(false), { 0L }, { true }
                )
                WebRemoteProtocol.isSymlinkPath = prevHook
                checkEq("[SEC-007] parent dir swapped to symlink mid-awaitPasteAck -> ACK_FAILED",
                    RemoteApiHelpers.PasteAckOutcome.ACK_FAILED, outcome)
            }

            // 5. Unanchored 1-arg readScreenshotError(file) & readPasteAck(file) MUST reject grandparent symlink & NTFS junction!
            val gpDir = File(tmpRoot, "gp_sym").apply { mkdirs() }
            val innerFiles = File(gpDir, "files").apply { mkdirs() }
            val errF = File(innerFiles, "remote_shot.err").apply { writeText("""{"ok":false,"error":"bridge_not_running"}""", Charsets.UTF_8) }
            val ackF = File(innerFiles, "bridge_paste.ack").apply { writeText("""{"ok":true,"rc":0,"seq":9,"ack":"cafe"}""", Charsets.UTF_8) }
            val gpNorm = gpDir.toPath().toAbsolutePath().normalize()
            WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == gpNorm }
            checkEq("[SEC-007] 1-arg readScreenshotError rejects grandparent symlink", null, RemoteApiHelpers.readScreenshotError(errF))
            checkEq("[SEC-007] 1-arg readPasteAck rejects grandparent symlink", null, RemoteApiHelpers.readPasteAck(ackF))
            WebRemoteProtocol.isSymlinkPath = prevHook
            if (junctionDir != null && junctionDir.exists()) {
                val jFiles = File(junctionDir, "jfiles").apply { mkdirs() }
                val jErr = File(jFiles, "remote_shot.err").apply { writeText("""{"ok":false,"error":"bridge_busy"}""", Charsets.UTF_8) }
                val jAck = File(jFiles, "bridge_paste.ack").apply { writeText("""{"ok":true,"rc":0,"seq":7,"ack":"beef"}""", Charsets.UTF_8) }
                checkEq("[SEC-007] 1-arg readScreenshotError rejects grandparent NTFS junction", null, RemoteApiHelpers.readScreenshotError(jErr))
                checkEq("[SEC-007] 1-arg readPasteAck rejects grandparent NTFS junction", null, RemoteApiHelpers.readPasteAck(jAck))
            }
        } finally {
            WebRemoteProtocol.isSymlinkPath = prevHook
            if (junctionDir != null) {
                try { java.nio.file.Files.deleteIfExists(junctionDir.toPath()) } catch (_: Throwable) {}
            }
            tmpRoot.walkBottomUp().forEach { f -> try { f.delete() } catch (_: Throwable) {} }
        }
    }

    private fun testCc7R2FeatQw02RemoteConfigAppearanceAndNightDim() {
        val base = LauncherState()
        val noGeo: (String) -> Pair<WeatherConfig?, String> = { null to "city_not_found" }

        for (wpMin in intArrayOf(0, 1, 2, 15, 60, 120, 360, 720, 1440)) {
            val (st, code) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("wallpaperIntervalMin" to wpMin), noGeo)
            check("[FEAT-QW-02] wallpaperIntervalMin=$wpMin accepted (code=$code)", st != null && st.appearance.wallpaperIntervalMin == wpMin)
        }
        for (badWp in listOf<Any?>(-1, 1441, "15", true)) {
            val (st, _) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("wallpaperIntervalMin" to badWp), noGeo)
            checkEq("[FEAT-QW-02] invalid wallpaperIntervalMin=$badWp rejected", null, st)
        }
        for (ambMin in intArrayOf(0, 1, 2, 3, 5, 15, 30, 60, 240)) {
            val (st, _) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("ambientTimeoutMin" to ambMin), noGeo)
            check("[FEAT-QW-02] ambientTimeoutMin=$ambMin accepted", st != null && st.appearance.ambientTimeoutMin == ambMin)
        }
        for (badAmb in listOf<Any?>(-1, 241, "5")) {
            checkEq("[FEAT-QW-02] invalid ambientTimeoutMin=$badAmb rejected", null,
                RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("ambientTimeoutMin" to badAmb), noGeo).first)
        }
        for (nDim in intArrayOf(30, 40, 55, 68, 82)) {
            val (st, _) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("nightDimPercent" to nDim), noGeo)
            check("[FEAT-QW-02] nightDimPercent=$nDim accepted", st != null && st.features.night.nightDimPercent == nDim)
        }
        for (badNDim in listOf<Any?>(29, 83, -5, "55")) {
            checkEq("[FEAT-QW-02] invalid nightDimPercent=$badNDim rejected", null,
                RemoteApiHelpers.applyRemoteConfigPatchDetailed(base, mapOf("nightDimPercent" to badNDim), noGeo).first)
        }
        val (patchedAll, msg) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(
            base,
            mapOf(
                "dimPercent" to 45,
                "nightDimPercent" to 70,
                "wallpaperIntervalMin" to 360,
                "ambientTimeoutMin" to 30,
                "dockPinnedOnly" to true,
                "showClock" to false
            ),
            noGeo
        )
        checkEq("[FEAT-QW-02] combined appearance/night patch code", "config_saved", msg)
        check("[FEAT-QW-02] combined patch applied all 6 fields",
            patchedAll != null &&
                patchedAll.appearance.dimPercent == 45 &&
                patchedAll.features.night.nightDimPercent == 70 &&
                patchedAll.appearance.wallpaperIntervalMin == 360 &&
                patchedAll.appearance.ambientTimeoutMin == 30 &&
                patchedAll.appearance.dockPinnedOnly &&
                !patchedAll.appearance.showClock)
    }

    private fun testCc7R2Bug062ManifestLegacyExternalStorage() {
        val mf = resolveRepoFile("AndroidManifest.xml")
        check("[BUG-062] AndroidManifest.xml found", mf != null)
        if (mf == null) return
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = mf.inputStream().use { dbf.newDocumentBuilder().parse(it) }
        val androidNs = "http://schemas.android.com/apk/res/android"
        val root = doc.documentElement
        checkEq("[BUG-062] versionName preserved at 3.2.2", "3.2.2", root.getAttributeNS(androidNs, "versionName"))
        checkEq("[BUG-062] versionCode preserved at 322", "322", root.getAttributeNS(androidNs, "versionCode"))
        val appEl = root.getElementsByTagName("application").item(0) as? org.w3c.dom.Element
        check("[BUG-062] <application> element present", appEl != null)
        checkEq("[BUG-062] android:requestLegacyExternalStorage == 'true'", "true",
            appEl?.getAttributeNS(androidNs, "requestLegacyExternalStorage"))
    }

    private fun testCc7R2Legal002ThirdPartyNoticesWikimediaAndWallpapers() {
        val nf = resolveRepoFile("THIRD_PARTY_NOTICES.txt")
        check("[LEGAL-002] THIRD_PARTY_NOTICES.txt found", nf != null)
        if (nf == null) return
        val txt = nf.readText(Charsets.UTF_8)
        check("[LEGAL-002] includes Wikimedia Commons attribution", txt.contains("Wikimedia Commons"))
        check("[LEGAL-002] includes CC BY 4.0 URI", txt.contains("https://creativecommons.org/licenses/by/4.0/"))
        check("[LEGAL-002] includes CC BY-SA 4.0 URI", txt.contains("https://creativecommons.org/licenses/by-sa/4.0/"))
        check("[LEGAL-002] includes crop/dim modification notice",
            txt.lowercase(Locale.ROOT).let { it.contains("crop") && it.contains("dim") })
        check("[LEGAL-002] documents bundled w1.webp..w5.webp provenance",
            txt.contains("w1.webp") && txt.contains("w5.webp"))
        check("[LEGAL-001] respects LEGAL_USER_DECISION (zero Bing mentions in notices)",
            !Regex("""\bbing\b""", RegexOption.IGNORE_CASE).containsMatchIn(txt) && !txt.contains("HPImageArchive"))
    }

    private fun testCc7R2Legal003ThirdPartyNoticesOpenMeteo() {
        val nf = resolveRepoFile("THIRD_PARTY_NOTICES.txt")
        check("[LEGAL-003] THIRD_PARTY_NOTICES.txt found", nf != null)
        if (nf == null) return
        val txt = nf.readText(Charsets.UTF_8)
        check("[LEGAL-003] includes Open-Meteo attribution & URL", txt.contains("Open-Meteo") && txt.contains("https://open-meteo.com/"))
        check("[LEGAL-003] includes CC BY 4.0 license URI", txt.contains("https://creativecommons.org/licenses/by/4.0/"))
        check("[LEGAL-003] includes Free API non-commercial <10,000 calls/day disclosure",
            txt.lowercase(Locale.ROOT).contains("non-commercial") && txt.contains("10,000"))
    }

    private fun testCc7P42UxQw01AppOrderingMoveToStart() {
        val methods = AppOrdering::class.java.declaredMethods.filter { it.name == "moveToStart" && it.parameterCount == 3 }
        val listMethod = methods.firstOrNull {
            it.parameterTypes[0] == List::class.java &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == List::class.java
        }?.apply { isAccessible = true }
        check("[UX-QW-01] AppOrdering exposes moveToStart(List, String, List): ShiftResult?", listMethod != null)
        if (listMethod == null) return

        fun invokeMove(visible: List<String>, pkg: String, allPinned: List<String>): AppOrdering.ShiftResult? =
            listMethod.invoke(AppOrdering, visible, pkg, allPinned) as? AppOrdering.ShiftResult

        // 1. Pinned app moves to index 0 within pinned zone [0, pinnedCount) and preserves offscreen pinned apps
        val visible = listOf("com.pin.a", "com.pin.b", "com.pin.c", "com.unpin.d", "com.unpin.e", "com.unpin.f")
        val allPinned = listOf("com.pin.a", "com.pin.b", "com.pin.c", "com.pin.offscreen")
        val rPin = invokeMove(visible, "com.pin.c", allPinned)
        check("[UX-QW-01] pinned app moveToStart returns ShiftResult", rPin != null)
        checkEq("[UX-QW-01] pinned app moves to index 0",
            listOf("com.pin.c", "com.pin.a", "com.pin.b", "com.unpin.d", "com.unpin.e", "com.unpin.f"), rPin?.newDockOrder)
        checkEq("[UX-QW-01] pinned app moveToStart updates newPinnedOrder keeping offscreen pinned",
            listOf("com.pin.c", "com.pin.a", "com.pin.b", "com.pin.offscreen"), rPin?.newPinnedOrder)

        // 2. Unpinned app moves to index pinnedCount (NEVER ahead of pinned apps!) and leaves newPinnedOrder null
        val rUnpin = invokeMove(visible, "com.unpin.f", allPinned)
        check("[UX-QW-01] unpinned app moveToStart returns ShiftResult", rUnpin != null)
        checkEq("[UX-QW-01] unpinned app moves to pinnedCount boundary (index 3), never ahead of pinned",
            listOf("com.pin.a", "com.pin.b", "com.pin.c", "com.unpin.f", "com.unpin.d", "com.unpin.e"), rUnpin?.newDockOrder)
        checkEq("[UX-QW-01] unpinned moveToStart leaves newPinnedOrder null", null, rUnpin?.newPinnedOrder)

        // 3. Already at zone start (index 0 for pinned, index pinnedCount for unpinned), missing pkg, or empty list -> null
        checkEq("[UX-QW-01] pinned already at index 0 -> null", null, invokeMove(visible, "com.pin.a", allPinned))
        checkEq("[UX-QW-01] unpinned already at pinnedCount -> null", null, invokeMove(visible, "com.unpin.d", allPinned))
        checkEq("[UX-QW-01] unknown package -> null", null, invokeMove(visible, "com.unknown.app", allPinned))
        checkEq("[UX-QW-01] empty list -> null", null, invokeMove(emptyList(), "com.pin.a", allPinned))

        // 4. All-unpinned catalog moves to index 0
        val onlyUnpinned = listOf("com.u.one", "com.u.two", "com.u.three")
        val rAllUnpin = invokeMove(onlyUnpinned, "com.u.three", emptyList())
        checkEq("[UX-QW-01] all-unpinned moveToStart moves to index 0",
            listOf("com.u.three", "com.u.one", "com.u.two"), rAllUnpin?.newDockOrder)

        // 5. Property check across 60 random catalogs: moveToStart never crosses pinned/unpinned boundary and matches computeMoveBounds
        val rng = java.util.Random(0x51A0_2026L)
        for (trial in 0 until 60) {
            val n = 2 + rng.nextInt(10)
            val pinCnt = rng.nextInt(n + 1)
            val cat = (0 until n).map { "com.app.item$it" }
            val pins = cat.take(pinCnt)
            for ((idx, pkg) in cat.withIndex()) {
                val isPin = idx < pinCnt
                val bounds = AppOrdering.computeMoveBounds(idx, n, pinCnt, isPin)
                val moved = invokeMove(cat, pkg, pins)
                val zoneStart = if (idx < pinCnt) 0 else pinCnt
                if (idx == zoneStart) {
                    checkEq("[UX-QW-01] trial=$trial idx=$idx at zoneStart returns null", null, moved)
                    checkEq("[UX-QW-01] trial=$trial canMoveLeft false at zoneStart", false, bounds.canMoveLeft)
                } else {
                    check("[UX-QW-01] trial=$trial idx=$idx moves directly to zoneStart=$zoneStart",
                        moved != null && moved.newDockOrder[zoneStart] == pkg &&
                            moved.newDockOrder.take(pinCnt).toSet() == pins.toSet())
                }
            }
        }
    }

    private fun testCc7P42Proto011IcoFullPngValidationAndBitDepth() {
        val buildM = WebRemoteIcons::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("buildIcoWrappingPng") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[PROTO-011] WebRemoteIcons exposes buildIcoWrappingPng", buildM != null)
        if (buildM == null) return

        fun wrapIco(png: ByteArray, sz: Int): ByteArray = try {
            buildM.invoke(WebRemoteIcons, png, sz) as ByteArray
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw (e.targetException ?: e)
        }

        fun makeSpecPng(w: Int, h: Int, bitDepth: Int, colorType: Int, corruptCrc: Boolean = false, omitIend: Boolean = false): ByteArray {
            val out = java.io.ByteArrayOutputStream(160)
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            fun putBe32(b: ByteArray, o: Int, v: Int) {
                b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
            }
            fun chunk(type: String, data: ByteArray, badCrc: Boolean = false) {
                val tb = type.toByteArray(Charsets.US_ASCII)
                val l4 = ByteArray(4); putBe32(l4, 0, data.size)
                out.write(l4); out.write(tb); out.write(data)
                var crc = java.util.zip.CRC32().apply { update(tb); update(data) }.value.toInt()
                if (badCrc) crc = crc xor 0x55
                val c4 = ByteArray(4); putBe32(c4, 0, crc); out.write(c4)
            }
            val ihdr = ByteArray(13).apply {
                putBe32(this, 0, w); putBe32(this, 4, h); this[8] = bitDepth.toByte(); this[9] = colorType.toByte()
            }
            chunk("IHDR", ihdr, badCrc = corruptCrc)
            val rawScan = ByteArray(1 + w * 4)
            val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
            val zOut = java.io.ByteArrayOutputStream()
            try {
                def.setInput(rawScan); def.finish()
                val buf = ByteArray(128)
                while (!def.finished()) { val n = def.deflate(buf); if (n > 0) zOut.write(buf, 0, n) else break }
            } finally { def.end() }
            chunk("IDAT", zOut.toByteArray())
            if (!omitIend) chunk("IEND", ByteArray(0))
            return out.toByteArray()
        }

        // 1. 24-byte truncated PNG header MUST throw IllegalArgumentException!
        val trunc24 = makeSpecPng(32, 32, 8, 6).copyOf(24)
        var rejectedTrunc24 = false
        try { wrapIco(trunc24, 32) } catch (_: IllegalArgumentException) { rejectedTrunc24 = true }
        checkEq("[PROTO-011] buildIcoWrappingPng rejects 24-byte truncated PNG", true, rejectedTrunc24)

        // 2. Corrupt IHDR CRC or missing IEND MUST throw IllegalArgumentException!
        var rejectedBadCrc = false
        try { wrapIco(makeSpecPng(32, 32, 8, 6, corruptCrc = true), 32) } catch (_: IllegalArgumentException) { rejectedBadCrc = true }
        checkEq("[PROTO-011] buildIcoWrappingPng rejects corrupt IHDR CRC PNG", true, rejectedBadCrc)

        var rejectedNoIend = false
        try { wrapIco(makeSpecPng(32, 32, 8, 6, omitIend = true), 32) } catch (_: IllegalArgumentException) { rejectedNoIend = true }
        checkEq("[PROTO-011] buildIcoWrappingPng rejects PNG missing IEND", true, rejectedNoIend)

        // 3. 8-bit RGBA (colorType=6) writes wBitCount = 32 (LE bytes at offset 12..13); 8-bit RGB (colorType=2) writes wBitCount = 24
        val icoRgba = wrapIco(makeSpecPng(32, 32, 8, 6), 32)
        val bitsRgba = (icoRgba[12].toInt() and 0xFF) or ((icoRgba[13].toInt() and 0xFF) shl 8)
        checkEq("[PROTO-011] RGBA PNG writes ICONDIRENTRY.wBitCount == 32", 32, bitsRgba)

        val icoRgb = wrapIco(makeSpecPng(32, 32, 8, 2), 32)
        val bitsRgb = (icoRgb[12].toInt() and 0xFF) or ((icoRgb[13].toInt() and 0xFF) shl 8)
        checkEq("[PROTO-011] RGB PNG writes ICONDIRENTRY.wBitCount == 24", 24, bitsRgb)

        // 4. Generated WebRemoteIcons.faviconIcoBytes remains valid
        val fav = WebRemoteIcons.faviconIcoBytes
        check("[PROTO-011] WebRemoteIcons.faviconIcoBytes remains valid (>=64B, type=1, count=1)",
            fav.size >= 64 && fav[2].toInt() == 1 && fav[4].toInt() == 1)
    }
}
