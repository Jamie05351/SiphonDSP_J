package app.siphondsp.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class BmwPeqStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun cacheClearAndColdStartPreserveEveryBankField() {
        val appData = temporaryFolder.newFolder("app-data")
        val persistent = File(appData, "no_backup")
        val cache = File(appData, "cache").apply { mkdirs() }
        File(cache, "transient/subdir").apply { mkdirs() }
        File(cache, "transient/subdir/entry.tmp").writeText("cache only")
        val expected = populatedState(enabled = true)

        assertTrue(BmwPeqStore(persistent).save(expected))
        cache.listFiles().orEmpty().forEach { assertTrue(it.deleteRecursively()) }

        val coldStartStore = BmwPeqStore(persistent)
        val restored = coldStartStore.load()
        assertEquals(BmwPeqStore.Source.PRIMARY, restored.source)
        assertStateEquals(expected, restored.state)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun missingPrimaryRestoresValidPersistentRecovery() {
        val store = BmwPeqStore(temporaryFolder.newFolder("missing-primary"))
        val expected = populatedState(enabled = true)
        assertTrue(store.save(expected))
        assertTrue(store.primaryPath().delete())

        val restored = BmwPeqStore(store.primaryPath().parentFile!!).load()
        assertEquals(BmwPeqStore.Source.RECOVERY, restored.source)
        assertStateEquals(expected, restored.state)
    }

    @Test
    fun corruptPrimaryDoesNotOverwriteValidSavedRecovery() {
        val store = BmwPeqStore(temporaryFolder.newFolder("corrupt-primary"))
        val expected = populatedState(enabled = true)
        assertTrue(store.save(expected))
        val recoveryBefore = store.recoveryPath().readBytes()
        store.primaryPath().writeText("BMW_PEQ_STATE_V2\nbad checksum\ntruncated")

        val restored = BmwPeqStore(store.primaryPath().parentFile!!).load()

        assertEquals(BmwPeqStore.Source.RECOVERY, restored.source)
        assertStateEquals(expected, restored.state)
        assertTrue(recoveryBefore.contentEquals(store.recoveryPath().readBytes()))
        assertFalse(store.primaryPath().readText().contains(expected.fullRangeBands.serialize()))
    }

    @Test
    fun deletingInternalAppDataRemovesStateWithoutExternalRecovery() {
        val appData = temporaryFolder.newFolder("clear-data")
        val persistent = File(appData, "no_backup")
        val store = BmwPeqStore(persistent)
        assertTrue(store.save(populatedState(enabled = true)))

        assertTrue(appData.deleteRecursively())
        val recreatedPersistent = File(appData, "no_backup").apply { mkdirs() }

        assertNull(BmwPeqStore(recreatedPersistent).load().state)
    }

    @Test
    fun disabledPeqWithPopulatedFiltersRestoresUnchanged() {
        val persistent = temporaryFolder.newFolder("disabled-populated")
        val expected = populatedState(enabled = false)
        assertTrue(BmwPeqStore(persistent).save(expected))

        val restored = BmwPeqStore(persistent).load()

        assertStateEquals(expected, restored.state)
        assertFalse(restored.state!!.enabled)
        assertTrue(restored.state.fullRangeBands.isNotEmpty())
    }

    @Test
    fun saveAfterCorruptionPreservesRecoveryWhenPrimaryWriteFails() {
        val store = BmwPeqStore(temporaryFolder.newFolder("failed-resave"))
        val previous = populatedState(enabled = true)
        assertTrue(store.save(previous))
        val recovery = store.recoveryPath().readBytes()
        store.primaryPath().writeText("corrupt")
        // A directory at the temporary-file path deterministically prevents only
        // the primary write, after recovery promotion would have happened.
        assertTrue(File(store.primaryPath().path + ".tmp").mkdir())

        assertFalse(store.save(previous.copy(preampDb = -9f)))

        assertTrue(recovery.contentEquals(store.recoveryPath().readBytes()))
        assertStateEquals(previous, store.load().state)
    }

    @Test
    fun invalidPrimaryIsNotPromotedToRecovery() {
        val store = BmwPeqStore(temporaryFolder.newFolder("invalid-primary"))
        val original = populatedState(enabled = true)
        assertTrue(store.save(original))
        val recoveryBefore = store.recoveryPath().readBytes()

        // A legacy V1 file has no checksum, so a preamp far outside validate()'s -30..12 dB
        // range still decodes cleanly -- structurally fine, semantically garbage.
        val invalidPayload = listOf(
            "true",
            "999.0",
            ParametricEqBandList().serialize(),
            ParametricEqBandList().serialize(),
            ParametricEqBandList().serialize(),
        ).joinToString("\n")
        store.primaryPath().writeText("BMW_PEQ_STATE_V1\n$invalidPayload")

        val next = original.copy(preampDb = -9f)
        assertTrue(store.save(next))

        assertTrue(recoveryBefore.contentEquals(store.recoveryPath().readBytes()))
        assertStateEquals(original, store.loadRecovery())
        assertStateEquals(next, store.load().state)
    }

    @Test
    fun aV2FileFromBeforeHighBandExistedLoadsWithAnEmptyHighBank() {
        // A real pre-High V2 save (added in the V2 -> V3 growth): no High line in the payload at
        // all, not an empty one -- exactly what every existing user's on-disk file looks like.
        val store = BmwPeqStore(temporaryFolder.newFolder("v2-no-high"))
        val payload = listOf(
            "true",
            "-2.5",
            ParametricEqBandList().apply { add(ParametricEqBand(90.0, 1.0, 1.0, uuid = UUID.randomUUID())) }.serialize(),
            // The retired Low and Mid banks: still read past, never loaded.
            ParametricEqBandList().apply { add(ParametricEqBand(60.0, 1.0, 1.0, uuid = UUID.randomUUID())) }.serialize(),
            ParametricEqBandList().serialize(),
        ).joinToString("\n")
        val checksum = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        store.primaryPath().writeText("BMW_PEQ_STATE_V2\n$checksum\n$payload")

        val loaded = store.load()

        assertEquals(BmwPeqStore.Source.PRIMARY, loaded.source)
        requireNotNull(loaded.state)
        assertEquals(1, loaded.state.fullRangeBands.size)
        assertEquals(90.0, loaded.state.fullRangeBands[0].frequency, 0.0)

        // Not force-migrated on read -- the file upgrades itself to V3 the next time it's saved.
        assertTrue(store.save(loaded.state))
        assertTrue(store.primaryPath().readText().startsWith("BMW_PEQ_STATE_V3\n"))
    }

    @Test
    fun saveAfterMissingPrimaryRetainsThePreviousRecovery() {
        val store = BmwPeqStore(temporaryFolder.newFolder("resave-missing"))
        val previous = populatedState(enabled = true)
        assertTrue(store.save(previous))
        assertTrue(store.primaryPath().delete())
        val next = previous.copy(preampDb = -9f)

        assertTrue(store.save(next))

        assertStateEquals(next, store.load().state)
        assertStateEquals(previous, store.loadRecovery())
    }

    private fun populatedState(enabled: Boolean) = BmwPeqState(
        enabled = enabled,
        preampDb = -4.5f,
        fullRangeBands = ParametricEqBandList().apply {
            add(band(31.5, 2.25, 0.71, ParametricEqFilterType.LOW_SHELF, ParametricEqChannel.LEFT_RIGHT, 1))
            add(band(4500.0, -1.75, 1.4, ParametricEqFilterType.HIGH_SHELF, ParametricEqChannel.RIGHT, 2))
        },
    )

    private fun band(
        frequency: Double,
        gain: Double,
        q: Double,
        type: ParametricEqFilterType,
        channel: ParametricEqChannel,
        id: Int,
    ) = ParametricEqBand(
        frequency,
        gain,
        q,
        type,
        channel,
        UUID.fromString("00000000-0000-0000-0000-${id.toString().padStart(12, '0')}"),
    )

    private fun assertStateEquals(expected: BmwPeqState, actual: BmwPeqState?) {
        requireNotNull(actual)
        assertEquals(expected.enabled, actual.enabled)
        assertEquals(expected.preampDb, actual.preampDb)
        assertBandsEqual(expected.fullRangeBands, actual.fullRangeBands)
    }

    private fun assertBandsEqual(expected: ParametricEqBandList, actual: ParametricEqBandList) {
        assertEquals(expected.size, actual.size)
        expected.indices.forEach { index ->
            val expectedBand = expected[index]
            val actualBand = actual[index]
            assertEquals(expectedBand.frequency, actualBand.frequency, 0.0)
            assertEquals(expectedBand.gain, actualBand.gain, 0.0)
            assertEquals(expectedBand.q, actualBand.q, 0.0)
            assertEquals(expectedBand.filterType, actualBand.filterType)
            assertEquals(expectedBand.channel, actualBand.channel)
            assertEquals(expectedBand.uuid, actualBand.uuid)
        }
    }
}
