package app.siphondsp.model.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeConfigRevisionStatusTest {
    private fun status(
        requestedDsp: Long = 0, activeDsp: Long = 0, lastDspSuccess: Boolean? = null,
        requestedPeq: Long = 0, activePeq: Long = 0, lastPeqSuccess: Boolean? = null,
    ) = app.siphondsp.interop.NativeConfigRevisionStatus(
        requestedDspRevision = requestedDsp, nativeActiveDspRevision = activeDsp,
        requestedPeqRevision = requestedPeq, nativeActivePeqRevision = activePeq,
        lastDspApplySuccess = lastDspSuccess, lastPeqApplySuccess = lastPeqSuccess,
        lastDspFailure = null, lastPeqFailure = null,
        dspRevisionRequestedAtMs = 1_000L, peqRevisionRequestedAtMs = 1_000L,
    )

    @Test fun neverConfiguredIsUninitializedNotMatch() {
        val s = status()
        assertEquals(
            app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.UNINITIALIZED, s.dspSyncState,
        )
        assertEquals(
            app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.UNINITIALIZED, s.peqSyncState,
        )
    }

    @Test fun matchingRevisionsAfterSuccessIsMatch() {
        val s = status(requestedDsp = 3, activeDsp = 3, lastDspSuccess = true)
        assertEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.MATCH, s.dspSyncState)
    }

    @Test fun mismatchedRevisionsWithNoFailureIsStaleNotError() {
        // In-flight: requested advanced but native hasn't acknowledged yet, no failure recorded.
        val s = status(requestedDsp = 4, activeDsp = 3, lastDspSuccess = null)
        assertEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.STALE, s.dspSyncState)
    }

    @Test fun explicitFailureIsErrorEvenThoughStructurallyAlsoAMismatch() {
        val s = status(requestedDsp = 4, activeDsp = 3, lastDspSuccess = false)
        assertEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.ERROR, s.dspSyncState)
    }

    @Test fun failedConfigurationNeverReportsRequestedAsActive() {
        // The whole point of the ack mechanism: a rejected/failed configure() must never advance
        // nativeActiveDspRevision to the requested value. This is a Kotlin-level sanity check that
        // ERROR and MATCH are mutually exclusive outcomes of the same status object.
        val s = status(requestedDsp = 5, activeDsp = 4, lastDspSuccess = false)
        assertNotEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.MATCH, s.dspSyncState)
        assertEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.ERROR, s.dspSyncState)
    }

    @Test fun mismatchDurationOnlyReportedWhileNotMatched() {
        val matched = status(requestedDsp = 3, activeDsp = 3, lastDspSuccess = true)
        assertNull(matched.dspMismatchDurationMs(nowMs = 5_000L))
        val stale = status(requestedDsp = 4, activeDsp = 3)
        assertEquals(4_000L, stale.dspMismatchDurationMs(nowMs = 5_000L))
    }

    @Test fun errorWithNoActualMismatchReportsNoDuration() {
        // Reproduces a validation-rejected configureNativeBmwDsp/configurePeqLocked call: the
        // rejection sets lastDspApplySuccess=false WITHOUT ever reaching next*RevisionLocked(),
        // so requested still equals active (whatever they last successfully agreed on) and
        // *RevisionRequestedAtMs still points at that earlier, already-resolved request. ERROR
        // is correctly reported (a failure did happen), but there is no revision mismatch, so no
        // duration should be shown -- and definitely not one measured off a stale timestamp that
        // predates this failure entirely.
        val s = status(requestedDsp = 3, activeDsp = 3, lastDspSuccess = false)
        assertEquals(app.siphondsp.interop.NativeConfigRevisionStatus.SyncState.ERROR, s.dspSyncState)
        assertNull(s.dspMismatchDurationMs(nowMs = 999_999L))
    }
}

class ParseNativeTruthSnapshotTest {
    private fun emptyBank(): DoubleArray = doubleArrayOf(0.0, 0.0, 0.0)

    private fun buildArray(peqEnabled: Boolean = false, fullBank: DoubleArray = emptyBank()): DoubleArray {
        val header = doubleArrayOf(48000.0, if (peqEnabled) 1.0 else 0.0, 0.0)
        return header + fullBank
    }

    @Test fun parsesSampleRateAndTheOneBank() {
        val snapshot = parseNativeTruthSnapshot(buildArray())
        assertNotNull(snapshot)
        assertEquals(48000.0, snapshot!!.sampleRate, 0.0)
        assertEquals(0, snapshot.peq.full.rawBandCount)
    }

    @Test fun parsesTheEngineStatusBlockAtTheEnd() {
        assertNull(parseNativeTruthSnapshot(buildArray())!!.status)  // an engine without it
        val mask = (app.siphondsp.model.DspStage.TILT.mask or app.siphondsp.model.DspStage.MBC.mask).toDouble()
        val status = doubleArrayOf(1.0, mask, 0.0, 0.0, 0.0, 2.0, -1.0, 0.0, 0.0, 0.0, 0.0, -6.0, 48000.0, 2.0)
        val snapshot = parseNativeTruthSnapshot(buildArray() + status)!!
        assertEquals(2f, snapshot.status!!.tiltDb, 0f)
        assertEquals(setOf(app.siphondsp.model.DspStage.TILT, app.siphondsp.model.DspStage.MBC), snapshot.status!!.activeStages)
    }

    @Test fun nullOnTooShortArray() {
        assertNull(parseNativeTruthSnapshot(doubleArrayOf(1.0, 2.0)))
    }

    @Test fun nullOnNullInput() {
        assertNull(parseNativeTruthSnapshot(null))
    }

    @Test fun parsesConfiguredPeqBands() {
        // One active band (gain != 0) in the full-range bank.
        val band = doubleArrayOf(1000.0, 3.0, 0.7, 0.0, 0.0, 1.0)
        val fullBank = doubleArrayOf(1.0, 1.0, 1.0) + band
        val snapshot = parseNativeTruthSnapshot(buildArray(peqEnabled = true, fullBank = fullBank))
        assertNotNull(snapshot)
        assertTrue(snapshot!!.peq.enabled)
        assertEquals(1, snapshot.peq.full.bands.size)
        val parsedBand = snapshot.peq.full.bands[0]
        assertEquals(1000.0, parsedBand.frequencyHz, 0.0)
        assertEquals(3.0, parsedBand.gainDb, 0.0)
        assertTrue(parsedBand.active)
    }

    @Test fun skippedNearZeroGainBandReportedAsInactive() {
        // type 0 (peak/bell), gain ~0 -- configurePeqLocked's build() drops this as a no-op, so
        // native's own peqBandSkipped() would have written the trailing "active" field as 0 here.
        val band = doubleArrayOf(1000.0, 0.0, 0.7, 0.0, 0.0, 0.0)
        val fullBank = doubleArrayOf(1.0, 0.0, 0.0) + band
        val snapshot = parseNativeTruthSnapshot(buildArray(fullBank = fullBank))
        assertNotNull(snapshot)
        assertEquals(1, snapshot!!.peq.full.bands.size)
        assertFalse(snapshot.peq.full.bands[0].active)
    }
}
