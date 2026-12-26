package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastSubtitlesTest {
    private fun cues(vararg c: CastCue) = c.toList()

    @Test fun vodStartPreprocessesBeforePlay() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        // the constructor seeks to 0: a gate is open, nothing may play
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(0))
        // the start gate waits for the preprocess time + one chunk (10 s + 10 s), so the first ahead chunk is
        // already processed too when playback begins
        val startWindow = 20_000L
        assertEquals(CastSubtitlePlanner.Range(0, startWindow), p.nextRange())
        assertNull(p.nextRange()) // one range in flight at a time
        p.complete(CastSubtitlePlanner.Range(0, startWindow), cues(CastCue(1000, 3000, "a", "b")))
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(0))
        assertTrue(p.playAllowed(19_999))
        // then ahead, in chunks, until the whole [position, position + 120 s) window is processed
        val chunk = CastSubtitlePlanner.DEFAULT_CHUNK_MS
        var end = startWindow
        while (end < 120_000L) {
            val r = p.nextRange()!!
            assertEquals(CastSubtitlePlanner.Range(end, end + chunk), r)
            p.complete(r, emptyList())
            end = r.endMs
        }
        assertEquals(120_000L, end)
        // the window is fully processed: nothing to do until the position moves
        assertNull(p.nextRange())
        p.onPosition(10_000)
        assertEquals(CastSubtitlePlanner.Range(120_000, 130_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(120_000, 130_000), emptyList())
        assertEquals(listOf(CastSubtitlePlanner.Range(0, 130_000)), p.processedRanges())
    }

    @Test fun seekToProcessedDoesNotReprocess() {
        val p = CastSubtitlePlanner(preprocessMs = 8_000, durationMs = 600_000)
        val g = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(0, 18_000), g) // 8 s preprocess + one 10 s chunk
        p.complete(g, emptyList())
        // play through the first 18 s, process ahead in chunks (a last sliver shorter than a chunk is not worth
        // splitting off at the end of the window)
        p.onPosition(3_000)
        val chunk = CastSubtitlePlanner.DEFAULT_CHUNK_MS
        while (true) { val r = p.nextRange() ?: break; p.complete(r, emptyList()) }
        assertEquals(listOf(CastSubtitlePlanner.Range(0, 118_000)), p.processedRanges())
        // seek back into processed content: allowed at once, no gate, nothing inside it reprocessed
        assertTrue(p.seek(50_000))
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(50_000))
        // ahead continues from the new position: the moved window [50, 170) starts with the next chunk at 118 s
        assertEquals(CastSubtitlePlanner.Range(118_000, 118_000 + chunk), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(118_000, 118_000 + chunk), emptyList())
        // seek forward to an unprocessed spot: gate opens there, a 8 s window
        assertFalse(p.seek(200_000))
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(200_000))
        assertEquals(CastSubtitlePlanner.Range(200_000, 208_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(200_000, 208_000), emptyList())
        assertTrue(p.playAllowed(200_000))
        assertTrue(p.isProcessed(207_999))
        assertFalse(p.isProcessed(208_000))
        // the earlier processed range is untouched
        assertTrue(p.isProcessed(127_999))
        assertFalse(p.isProcessed(128_000))
    }

    @Test fun seekIntoPartiallyProcessedRangeOnlyProcessesTheGap() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        p.complete(p.nextRange()!!, emptyList()) // [0, 20000): 10 s preprocess + one chunk
        // seek to an unprocessed spot: its window [30000, 40000) is processed, gate clears
        assertFalse(p.seek(30_000))
        assertEquals(CastSubtitlePlanner.Range(30_000, 40_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(30_000, 40_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(30_000))
        // seek into processed content: allowed at once, nothing to wait for
        assertTrue(p.seek(35_000))
        assertTrue(p.playAllowed(35_000))
        // seek to 25 s: unprocessed; its window [25000, 35000) has [30000, 35000) already processed
        assertFalse(p.seek(25_000))
        assertTrue(p.gateOpen())
        assertEquals(CastSubtitlePlanner.Range(25_000, 30_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(25_000, 30_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(25_000))
        assertEquals(listOf(CastSubtitlePlanner.Range(0, 20_000), CastSubtitlePlanner.Range(25_000, 40_000)), p.processedRanges())
    }

    @Test fun playbackStopsWhenProcessedRangeEnds() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        p.complete(p.nextRange()!!, emptyList()) // [0, 20000)
        // serve the rest of the [position, position + 120 s) window
        while (true) { val r = p.nextRange() ?: break; p.complete(r, emptyList()) }
        assertEquals(listOf(CastSubtitlePlanner.Range(0, 120_000)), p.processedRanges())
        // the worker has nothing more to do only if ahead is done; simulate position reaching 120 s
        p.onPosition(119_990)
        assertTrue(p.playAllowed(119_990))
        p.onPosition(120_000)
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(120_000))
        assertEquals(CastSubtitlePlanner.Range(120_000, 130_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(120_000, 130_000), emptyList())
        assertTrue(p.playAllowed(120_000))
        assertEquals(10_000L, p.remainingCoveredMs(120_000))
        assertEquals(1L, p.remainingCoveredMs(129_999))
        assertEquals(0L, p.remainingCoveredMs(130_000))
    }

    @Test fun vodEndNoGatePastDuration() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 25_000)
        assertEquals(CastSubtitlePlanner.Range(0, 20_000), p.nextRange()!!)
        p.complete(CastSubtitlePlanner.Range(0, 20_000), emptyList())
        // seek near the end: window capped at duration
        assertFalse(p.seek(20_000))
        assertEquals(CastSubtitlePlanner.Range(20_000, 25_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(20_000, 25_000), emptyList())
        assertTrue(p.playAllowed(20_000))
        p.onPosition(25_000)
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(25_000))
        assertNull(p.nextRange())
        // seek past the end: allowed
        assertTrue(p.seek(30_000))
        assertTrue(p.playAllowed(30_000))
    }

    @Test fun liveWaitsForPreprocessWindowThenProcesses() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, live = true)
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(0))
        assertNull(p.nextRange()) // the stream has not arrived yet
        // the live start gate waits for the preprocess time only (no extra chunk: the live window is short)
        p.updateLiveEdge(10_000)
        assertEquals(CastSubtitlePlanner.Range(0, 10_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(0, 10_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(0))
        // ahead: short live chunks (~ one live segment) as far as the stream has arrived, never past the edge
        val chunk = CastSubtitlePlanner.LIVE_CHUNK_MS
        var edge = 10_000L
        var end = 10_000L
        while (edge < 62_000L) {
            // the stream grows by one segment; the planner hands out what has arrived, one live chunk at a time
            edge += 4_000L
            p.updateLiveEdge(edge)
            val r = p.nextRange()!!
            assertEquals(CastSubtitlePlanner.Range(end, minOf(end + chunk, edge)), r)
            p.complete(r, emptyList())
            end = r.endMs
        }
        assertEquals(62_000L, end)
        assertNull(p.nextRange())
    }

    @Test fun liveSeekToUnprocessedWaitsForEdge() {
        val p = CastSubtitlePlanner(preprocessMs = 8_000, live = true)
        p.updateLiveEdge(8_000)
        p.complete(p.nextRange()!!, emptyList()) // [0,8000)
        assertTrue(p.playAllowed(0))
        p.updateLiveEdge(50_000)
        // seek to 30 s: the window [30,38) is within the edge, handed out as one 8 s gate window (a gate is not
        // cut into live chunks; only the ahead work is)
        assertFalse(p.seek(30_000))
        assertEquals(CastSubtitlePlanner.Range(30_000, 38_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(30_000, 38_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(30_000))
        // seek to 48 s: window [48,56) past the edge -> waits until the edge reaches 56 s
        assertFalse(p.seek(48_000))
        assertNull(p.nextRange())
        p.updateLiveEdge(55_000)
        assertNull(p.nextRange())
        p.updateLiveEdge(56_000)
        assertEquals(CastSubtitlePlanner.Range(48_000, 56_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(48_000, 56_000), emptyList())
        assertTrue(p.playAllowed(48_000))
    }

    @Test fun livePlaybackPausesAtTheProcessedFrontierUntilTheNextWindowIsProcessed() {
        // strict on live too: unprocessed content is never played (no subtitles, no play)
        val p = CastSubtitlePlanner(preprocessMs = 8_000, live = true)
        p.updateLiveEdge(12_000)
        p.complete(p.nextRange()!!, emptyList()) // [0,8000)
        // the ahead work is handed out as a short live chunk [8,12)
        val ahead = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(8_000, 12_000), ahead)
        // playback reaches the processed frontier while only [8,12) is in flight
        p.onPosition(8_000)
        assertTrue(p.gateOpen())
        assertTrue(p.isLiveContinuationGate())
        assertFalse(p.playAllowed(8_000))
        assertTrue(p.inFlightCoversGate()) // the in-flight chunk covers what the continuation gate needs
        // the continuation gate only needs what has arrived: once that chunk is done it clears and playback continues
        p.complete(ahead, emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(8_000))
    }

    @Test fun liveContinuationGateWaitsForNewlyArrivedContent() {
        val p = CastSubtitlePlanner(preprocessMs = 8_000, live = true)
        p.updateLiveEdge(8_000)
        p.complete(p.nextRange()!!, emptyList()) // [0,8000)
        p.onPosition(8_000)
        assertTrue(p.isLiveContinuationGate())
        assertFalse(p.playAllowed(8_000))
        // the edge is at the gate: nothing to hand out yet
        assertNull(p.nextRange())
        // new audio arrives: one live chunk is processed and the gate clears at once (only what arrived is needed)
        p.updateLiveEdge(12_000)
        assertEquals(CastSubtitlePlanner.Range(8_000, 12_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(8_000, 12_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(8_000))
    }

    @Test fun visibleCuesAreRollingLinesEndingWithTheCurrentSentence() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        val list = cues(
            CastCue(1_000, 3_000, "a", "A"),
            CastCue(2_000, 4_000, "b", "B"),
            CastCue(2_500, 3_500, "c", "C"),
            CastCue(5_000, 7_000, "d", "D"),
        )
        p.complete(p.nextRange()!!, list)
        // before a cue's start it is not shown at all
        assertEquals(emptyList<CastCue>(), p.visibleCues(500, 2))
        assertEquals(listOf("A"), p.visibleCues(1_500, 2).map { it.text })
        assertEquals(listOf("B", "C"), p.visibleCues(2_600, 2).map { it.text })
        assertEquals(listOf("A", "B", "C"), p.visibleCues(2_600, 5).map { it.text })
        // the newest line is the sentence being spoken now; older lines scroll up until the line limit
        assertEquals(listOf("B", "C"), p.visibleCues(4_000, 2).map { it.text })
        assertEquals(listOf("C", "D"), p.visibleCues(5_000, 2).map { it.text })
        // old lines stay until newer ones push them out (rolling)
        assertEquals(listOf("C", "D"), p.visibleCues(8_000, 2).map { it.text })
        assertTrue(p.visibleCues(5_000, 0).isEmpty())
    }

    @Test fun parallelRangesAreHandedOutAndMergeCuesOnce() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000, maxParallel = 3)
        // the start gate (10 s preprocess + one 10 s chunk = 20 s) is shared by up to 3 workers in pieces
        val a = p.nextRange()!!
        val b = p.nextRange()!!
        val c = p.nextRange()!!
        assertNull(p.nextRange())
        assertEquals(0L, a.startMs)
        assertEquals(a.endMs, b.startMs)
        assertEquals(b.endMs, c.startMs)
        assertEquals(20_000L, c.endMs)
        assertFalse(p.playAllowed(0))
        p.complete(a, cues(CastCue(1_000, 2_000, "x", "X")))
        assertFalse(p.playAllowed(0)) // the gate needs the whole window
        p.complete(b, cues(CastCue(5_000, 6_000, "y", "Y")))
        p.complete(c, cues(CastCue(8_000, 9_000, "z", "Z")))
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(0))
        assertEquals(listOf("X", "Y", "Z"), p.cueSnapshot().map { it.text })
        // a range in flight is not handed out twice, also with several workers and interleaved completion
        val chunk = CastSubtitlePlanner.DEFAULT_CHUNK_MS
        val d = p.nextRange()!!
        val e = p.nextRange()!!
        val f = p.nextRange()!!
        assertEquals(d.startMs, 20_000L)
        assertEquals(d.endMs, e.startMs)
        assertEquals(e.endMs, f.startMs)
        assertEquals(20_000L + 3 * chunk, f.endMs)
        // up to 3 workers at a time: with three in flight nothing more is handed out
        assertNull(p.nextRange())
        p.complete(f, emptyList())
        p.complete(d, emptyList())
        p.complete(e, emptyList())
        // the rest of the [0, 120 s) window is processed in chunks until it is fully covered
        var end = 20_000L + 3 * chunk
        while (end < 120_000L) {
            val r = p.nextRange()!!
            assertEquals(end, r.startMs)
            assertEquals(end + chunk, r.endMs)
            p.complete(r, emptyList())
            end = r.endMs
        }
        assertEquals(listOf(CastSubtitlePlanner.Range(0, 120_000)), p.processedRanges())
        // the whole [0, 120 s) window is covered: nothing more until the position moves
        assertNull(p.nextRange())
        p.onPosition(10_000)
        val next = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(120_000, 130_000), next)
    }

    @Test fun duplicateCuesFromParallelRangesAreRemoved() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        p.complete(p.nextRange()!!, cues(
            CastCue(1_000, 2_000, "same", "Same"),
            CastCue(1_050, 2_050, "same", "Same"), // same sentence recognized twice with a slightly different time
            CastCue(3_000, 4_000, "other", "Other"),
        ))
        assertEquals(listOf("Same", "Other"), p.cueSnapshot().map { it.text })
    }

    @Test fun extendedRangeOwnsTheWholeSentenceOverTheParallelFragment() {
        // two workers: one processes [0,10), the next [10,20) starts at the same time; the first's sentence runs to 12
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000, maxParallel = 2)
        val a = p.nextRange()!!
        val b = p.nextRange()!!
        assertEquals(0L, a.startMs); assertEquals(a.endMs, b.startMs)
        val bStart = b.startMs
        // b finishes first with a fragment of the sentence that began before its start
        p.complete(b, cues(CastCue(bStart + 200, bStart + 800, "jp", "fragment")))
        // a finishes, extended past b's start to the end of the sentence at bStart + 1 s
        p.complete(a, cues(CastCue(a.endMs - 1_000, bStart + 1_000, "jp", "whole sentence")), actualEndMs = bStart + 1_000)
        assertEquals(listOf("whole sentence"), p.cueSnapshot().map { it.text })
        // the processed range covers the extension
        assertTrue(p.isProcessed(bStart + 999))
    }

    @Test fun extendedRangeDropsFragmentThatCompletedLater() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000, maxParallel = 2)
        val a = p.nextRange()!!
        val b = p.nextRange()!!
        val bStart = b.startMs
        p.complete(a, cues(CastCue(a.endMs - 1_000, bStart + 1_000, "jp", "whole sentence")), actualEndMs = bStart + 1_000)
        p.complete(b, cues(CastCue(bStart + 200, bStart + 800, "jp", "fragment"), CastCue(14_000, 15_000, "jp2", "next")))
        assertEquals(listOf("whole sentence", "next"), p.cueSnapshot().map { it.text })
    }

    @Test fun idleWorkersProcessAheadWhileTheGateWindowIsSharedByOthers() {
        // 4 workers: two take a 8 s seek gate in 4 s pieces, the other two immediately work ahead
        val p = CastSubtitlePlanner(preprocessMs = 8_000, durationMs = 600_000, maxParallel = 4)
        // serve the start gate (8 s preprocess + one 10 s chunk = 18 s) in 4 pieces of 4.5 s
        val start = (1..4).map { p.nextRange()!! }
        assertEquals(0L, start.first().startMs)
        assertEquals(18_000L, start.last().endMs)
        assertNull(p.nextRange())
        for (r in start) p.complete(r, emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(0))
        // seek to an unprocessed spot: its 8 s window is split between two workers (4 s each)
        assertFalse(p.seek(100_000))
        val g1 = p.nextRange()!!
        val g2 = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(100_000, 104_000), g1)
        assertEquals(CastSubtitlePlanner.Range(104_000, 108_000), g2)
        // the gate window is already being processed by those two: the other workers are free to work ahead
        val ahead1 = p.nextRange()!!
        val ahead2 = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(108_000, 118_000), ahead1)
        assertEquals(CastSubtitlePlanner.Range(118_000, 128_000), ahead2)
        assertNull(p.nextRange()) // all 4 workers busy
        // the gate clears as soon as its window is processed, the ahead ranges being in flight do not block it
        p.complete(g1, emptyList())
        assertTrue(p.gateOpen())
        p.complete(g2, emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(100_000))
        // completed ahead ranges are not handed out again; the next worker continues at their end
        p.complete(ahead1, emptyList())
        p.complete(ahead2, emptyList())
        assertEquals(CastSubtitlePlanner.Range(128_000, 138_000), p.nextRange())
    }

    @Test fun abortReleasesInFlightWithoutMarkingProcessed() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        val r = p.nextRange()!!
        assertNull(p.nextRange())
        p.abort(r)
        assertFalse(p.isProcessed(0))
        assertEquals(r, p.nextRange())
    }

    @Test fun durationKnownLaterOpensGateWhenMediaEnds() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000)
        // duration unknown at first: no cap, gate stays until processed
        p.complete(p.nextRange()!!, emptyList())
        assertTrue(p.playAllowed(0))
        p.setDuration(5_000)
        // a seek past the newly known end is allowed
        assertTrue(p.seek(9_000))
        assertTrue(p.playAllowed(9_000))
    }

    @Test fun inFlightRangeCoveringGateWindowIsNotPreempted() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        val first = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(0, 20_000), first) // 10 s preprocess + one 10 s chunk
        assertTrue(p.inFlightCoversGate()) // the start window itself is in flight
        p.complete(first, emptyList())
        // ahead work is in flight: [20, 20 + chunk)
        val ahead = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(20_000, 20_000 + CastSubtitlePlanner.DEFAULT_CHUNK_MS), ahead)
        assertFalse(p.inFlightCoversGate()) // no gate open
        // a seek to the start of the range in flight: its window [20,30) is just covered by the in-flight ahead range
        assertFalse(p.seek(20_000))
        assertTrue(p.inFlightCoversGate())
        // a seek whose window extends past the in-flight range: [25,35) is not fully covered
        assertFalse(p.seek(25_000))
        assertFalse(p.inFlightCoversGate())
        // seeking to an already processed position clears the gate
        assertTrue(p.seek(5_000))
        assertFalse(p.inFlightCoversGate())
        // a completed ahead range no longer counts as in flight (and its window is processed, so the gate clears)
        assertFalse(p.seek(20_000))
        assertTrue(p.inFlightCoversGate())
        p.complete(ahead, emptyList())
        assertFalse(p.inFlightCoversGate())
    }

    @Test fun endsAtOrBeforeOnlyAppliesToVodWithKnownDuration() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 30_000)
        assertFalse(p.endsAtOrBefore(29_999))
        assertTrue(p.endsAtOrBefore(30_000))
        val unknown = CastSubtitlePlanner(preprocessMs = 10_000)
        assertFalse(unknown.endsAtOrBefore(1_000_000_000L))
        val live = CastSubtitlePlanner(preprocessMs = 10_000, live = true)
        live.updateLiveEdge(100_000)
        assertFalse(live.endsAtOrBefore(100_000))
    }

    @Test fun preprocessSecondsClampedConstants() {
        assertEquals(8, CastSubtitlePlanner.MIN_PREPROCESS_SEC)
        assertEquals(60, CastSubtitlePlanner.MAX_PREPROCESS_SEC)
        assertEquals(120_000L, CastSubtitlePlanner.DEFAULT_AHEAD_MS)
        assertEquals(30, CastSubtitlePlanner.MIN_AHEAD_SEC)
        assertEquals(600, CastSubtitlePlanner.MAX_AHEAD_SEC)
    }

    @Test fun startGateWaitsForPreprocessPlusOneChunkWithParallelWorkers() {
        // 10 s preprocess, 2 workers: the start window is 20 s (10 s preprocess + one 10 s chunk), split in two
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000, maxParallel = 2)
        val a = p.nextRange()!!
        val b = p.nextRange()!!
        assertEquals(CastSubtitlePlanner.Range(0, 10_000), a)
        assertEquals(CastSubtitlePlanner.Range(10_000, 20_000), b)
        // the preprocess time alone is not enough to start
        p.complete(a, emptyList())
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(0))
        p.complete(b, emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(0))
        // a seek gate (not the start) only waits for the preprocess time and is also shared by the two workers
        assertFalse(p.seek(100_000))
        assertEquals(CastSubtitlePlanner.Range(100_000, 105_000), p.nextRange())
        assertEquals(CastSubtitlePlanner.Range(105_000, 110_000), p.nextRange())
    }

    @Test fun seekGateWaitsForPreprocessTimeOnly() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        p.complete(p.nextRange()!!, emptyList())
        assertFalse(p.seek(100_000))
        assertEquals(CastSubtitlePlanner.Range(100_000, 110_000), p.nextRange())
        p.complete(CastSubtitlePlanner.Range(100_000, 110_000), emptyList())
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(100_000))
    }

    @Test fun bypassSkipsGatingAndProcessing() {
        val p = CastSubtitlePlanner(preprocessMs = 10_000, durationMs = 600_000)
        assertFalse(p.playAllowed(0))
        p.setBypass(true)
        assertTrue(p.bypass())
        assertFalse(p.gateOpen())
        assertNull(p.nextRange()) // nothing is preprocessed
        assertTrue(p.playAllowed(0)) // playback is never held
        assertTrue(p.seek(200_000))
        assertFalse(p.gateOpen())
        p.onPosition(250_000)
        assertFalse(p.gateOpen())
        assertTrue(p.playAllowed(250_000))
        // turning it back on: the position is unprocessed again, so a gate opens there
        p.setBypass(false)
        p.onPosition(250_000)
        assertTrue(p.gateOpen())
        assertFalse(p.playAllowed(250_000))
        assertEquals(CastSubtitlePlanner.Range(250_000, 260_000), p.nextRange())
    }

    @Test fun aheadWindowIsConfigurable() {
        val small = CastSubtitlePlanner(preprocessMs = 10_000, aheadMs = 30_000, durationMs = 600_000)
        small.complete(small.nextRange()!!, emptyList()) // [0, 20 s)
        var end = 20_000L
        while (true) {
            val r = small.nextRange() ?: break
            assertEquals(end, r.startMs)
            small.complete(r, emptyList())
            end = r.endMs
        }
        // the ahead window ends at position + aheadMs; the last chunk starts before that
        assertTrue(end in 30_000L..40_000L)
        assertEquals(listOf(CastSubtitlePlanner.Range(0, end)), small.processedRanges())
        val wide = CastSubtitlePlanner(preprocessMs = 10_000, aheadMs = 600_000, durationMs = 900_000)
        wide.complete(wide.nextRange()!!, emptyList())
        var e = 20_000L
        while (true) {
            val r = wide.nextRange() ?: break
            assertEquals(e, r.startMs)
            wide.complete(r, emptyList())
            e = r.endMs
        }
        assertTrue(e in 600_000L..610_000L)
    }
}
