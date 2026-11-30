package com.malaron.atlasstream.client.diagnostics;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.malaron.atlasstream.lod.SectionLod;

public final class LodPerformanceStats {
	private static final Map<SectionLod, Metrics> METRICS = new EnumMap<>(SectionLod.class);
	private static final ThreadLocal<Metrics> ACTIVE_PREPARE = new ThreadLocal<>();
	private static volatile boolean recording;
	private static long sampleStartNanos;
	private static long filterNanos;
	private static long filterCalls;
	private static long animationBlendNanos;
	private static long animationBlendRequests;
	private static long animationBlendBuilds;
	private static long nearRefreshNanos;
	private static long nearRefreshCalls;
	private static long nearRefreshPeakNanos;
	private static long nearPressureNanos;
	private static long nearPressureCalls;
	private static long nearPressureEvictions;
	private static long nearDecommittedPages;
	private static long nearDecommitCalls;
	private static long nearPrepareNanos;
	private static long nearPrepareCalls;
	private static long nearPreparePeakNanos;
	private static long nearUploadNanos;
	private static long nearUploadCalls;
	private static long nearUploadPeakNanos;
	private static long irisSamplerRefreshNanos;
	private static long irisSamplerRefreshCalls;
	private static long irisSamplerRefreshPeakNanos;
	private static long filterCacheHits;
	private static long filterCacheMisses;
	private static long batchClearNanos;
	private static long batchClearCalls;
	private static long batchClearRegions;
	private static long tileRequested;
	private static long tileResident;
	private static long tileLoading;
	private static long tileAdmissionBlocked;
	private static long tileNearAdmissionBlocked;
	private static double tileNearestBlockedDistance = Double.POSITIVE_INFINITY;
	private static long tileQueueRejected;
	private static long tileQueued;
	private static long tileBuilt;
	private static long tileUploaded;
	private static long tileUploadNanos;
	private static long tileUploadTicks;
	private static long tileUploadBudgetTicks;
	private static long tileUploadWaiting;
	private static final List<Long> FRAME_NANOS = new ArrayList<>();
	private static final List<SlowFrame> SLOW_FRAMES = new ArrayList<>();
	private static final long SLOW_FRAME_THRESHOLD_NANOS = 50_000_000L;
	private static final int MAX_SLOW_FRAMES = 10;
	private static final ThreadLocal<FrameWork> ACTIVE_FRAME = new ThreadLocal<>();
	private static long slowFrameCount;

	static {
		for (SectionLod lod : SectionLod.values()) {
			METRICS.put(lod, new Metrics());
		}
	}

	private LodPerformanceStats() {
	}

	public static synchronized void start() {
		for (Metrics metrics : METRICS.values()) {
			metrics.reset();
		}
		filterNanos = 0;
		filterCalls = 0;
		animationBlendNanos = 0;
		animationBlendRequests = 0;
		animationBlendBuilds = 0;
		nearRefreshNanos = 0;
		nearRefreshCalls = 0;
		nearRefreshPeakNanos = 0;
		nearPressureNanos = 0;
		nearPressureCalls = 0;
		nearPressureEvictions = 0;
		nearDecommittedPages = 0;
		nearDecommitCalls = 0;
		nearPrepareNanos = 0;
		nearPrepareCalls = 0;
		nearPreparePeakNanos = 0;
		nearUploadNanos = 0;
		nearUploadCalls = 0;
		nearUploadPeakNanos = 0;
		irisSamplerRefreshNanos = 0;
		irisSamplerRefreshCalls = 0;
		irisSamplerRefreshPeakNanos = 0;
		filterCacheHits = 0;
		filterCacheMisses = 0;
		batchClearNanos = 0;
		batchClearCalls = 0;
		batchClearRegions = 0;
		tileRequested = 0;
		tileResident = 0;
		tileLoading = 0;
		tileAdmissionBlocked = 0;
		tileNearAdmissionBlocked = 0;
		tileNearestBlockedDistance = Double.POSITIVE_INFINITY;
		tileQueueRejected = 0;
		tileQueued = 0;
		tileBuilt = 0;
		tileUploaded = 0;
		tileUploadNanos = 0;
		tileUploadTicks = 0;
		tileUploadBudgetTicks = 0;
		tileUploadWaiting = 0;
		SLOW_FRAMES.clear();
		slowFrameCount = 0;
		sampleStartNanos = System.nanoTime();
		recording = true;
	}

	public static boolean isRecording() {
		return recording;
	}

	public static long sampleDurationSeconds() {
		return 30;
	}

	public static void beginFrame() {
		if (recording) {
			ACTIVE_FRAME.set(new FrameWork(System.nanoTime()));
		} else {
			ACTIVE_FRAME.remove();
		}
	}

	public static synchronized void recordFilter(
		long elapsedNanos,
		int highSectionCount,
		int lowSectionCount
	) {
		if (!recording) {
			return;
		}
		filterNanos += elapsedNanos;
		filterCalls++;
		FrameWork frame = ACTIVE_FRAME.get();
		if (frame != null) {
			frame.filterNanos += elapsedNanos;
		}
		Metrics activePrepare = ACTIVE_PREPARE.get();
		if (activePrepare != null) {
			activePrepare.filterNanosDuringPrepare += elapsedNanos;
		}
		METRICS.get(SectionLod.HIGH_RESOLUTION).sections += highSectionCount;
		METRICS.get(SectionLod.LOW_RESOLUTION).sections += lowSectionCount;
	}

	public static void beginPrepare(SectionLod lod) {
		if (recording) {
			ACTIVE_PREPARE.set(METRICS.get(lod));
		}
	}

	public static synchronized void recordPrepare(SectionLod lod, long elapsedNanos) {
		Metrics metrics = ACTIVE_PREPARE.get();
		ACTIVE_PREPARE.remove();
		if (recording && metrics != null) {
			metrics.prepareNanos += Math.max(0, elapsedNanos - metrics.filterNanosDuringPrepare);
			metrics.filterNanosDuringPrepare = 0;
			metrics.prepareCalls++;
		}
	}

	public static synchronized void recordDraw(SectionLod lod, long elapsedNanos) {
		if (recording) {
			Metrics metrics = METRICS.get(lod);
			metrics.drawNanos += elapsedNanos;
			metrics.drawCalls++;
		}
	}

	public static synchronized void recordAnimationBlend(long elapsedNanos) {
		if (recording) {
			animationBlendNanos += elapsedNanos;
			animationBlendRequests++;
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.animationBlendNanos += elapsedNanos;
			}
		}
	}

	public static synchronized void recordAnimationBlendBuild() {
		if (recording) {
			animationBlendBuilds++;
		}
	}

	public static synchronized void recordNearRefresh(long elapsedNanos) {
		if (recording) {
			nearRefreshNanos += elapsedNanos;
			nearRefreshCalls++;
			nearRefreshPeakNanos = Math.max(nearRefreshPeakNanos, elapsedNanos);
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.nearRefreshNanos += elapsedNanos;
			}
		}
	}

	public static synchronized void recordNearPressure(long elapsedNanos, int evictions) {
		if (recording) {
			nearPressureNanos += elapsedNanos;
			nearPressureCalls++;
			nearPressureEvictions += evictions;
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.nearPressureNanos += elapsedNanos;
				frame.nearPressureEvictions += evictions;
			}
		}
	}

	public static synchronized void recordNearPrepare(long elapsedNanos) {
		if (recording) {
			nearPrepareNanos += elapsedNanos;
			nearPrepareCalls++;
			nearPreparePeakNanos = Math.max(nearPreparePeakNanos, elapsedNanos);
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.nearPrepareNanos += elapsedNanos;
			}
		}
	}

	public static synchronized void recordNearDecommit(int pages, int calls) {
		if (recording) {
			nearDecommittedPages += pages;
			nearDecommitCalls += calls;
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.nearDecommittedPages += pages;
				frame.nearDecommitCalls += calls;
			}
		}
	}

	public static synchronized void recordNearUpload(long elapsedNanos) {
		if (recording) {
			nearUploadNanos += elapsedNanos;
			nearUploadCalls++;
			nearUploadPeakNanos = Math.max(nearUploadPeakNanos, elapsedNanos);
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.nearUploadNanos += elapsedNanos;
			}
		}
	}

	public static synchronized void recordIrisSamplerRefresh(long elapsedNanos) {
		if (recording) {
			irisSamplerRefreshNanos += elapsedNanos;
			irisSamplerRefreshCalls++;
			irisSamplerRefreshPeakNanos = Math.max(irisSamplerRefreshPeakNanos, elapsedNanos);
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.irisSamplerRefreshNanos += elapsedNanos;
			}
		}
	}

	public static synchronized void recordFilterCacheHit() {
		if (recording) {
			filterCacheHits++;
		}
	}

	public static synchronized void recordFilterCacheMiss() {
		if (recording) {
			filterCacheMisses++;
		}
	}

	public static synchronized void recordBatchClear(long elapsedNanos, int regionCount) {
		if (recording) {
			batchClearNanos += elapsedNanos;
			batchClearCalls++;
			batchClearRegions += regionCount;
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.batchClearNanos += elapsedNanos;
				frame.batchClearRegions += regionCount;
			}
		}
	}

	public static synchronized void recordFrame(long elapsedNanos) {
		FrameWork work = ACTIVE_FRAME.get();
		ACTIVE_FRAME.remove();
		if (recording) {
			FRAME_NANOS.add(elapsedNanos);
			if (work != null && elapsedNanos >= SLOW_FRAME_THRESHOLD_NANOS) {
				slowFrameCount++;
				SLOW_FRAMES.add(new SlowFrame(
					work.startedNanos - sampleStartNanos,
					elapsedNanos,
					work
				));
				SLOW_FRAMES.sort(Comparator.comparingLong(SlowFrame::elapsedNanos).reversed());
				if (SLOW_FRAMES.size() > MAX_SLOW_FRAMES) {
					SLOW_FRAMES.removeLast();
				}
			}
		}
	}

	public static synchronized void recordTileRequested() {
		if (recording) {
			tileRequested++;
		}
	}

	public static synchronized void recordTileResident() {
		if (recording) {
			tileResident++;
		}
	}

	public static synchronized void recordTileLoading() {
		if (recording) {
			tileLoading++;
		}
	}

	public static synchronized void recordTileAdmissionBlocked(double distance, double nearDistance) {
		if (recording) {
			tileAdmissionBlocked++;
			tileNearestBlockedDistance = Math.min(tileNearestBlockedDistance, distance);
			if (distance <= nearDistance) {
				tileNearAdmissionBlocked++;
			}
		}
	}

	public static synchronized void recordTileQueueRejected() {
		if (recording) {
			tileQueueRejected++;
		}
	}

	public static synchronized void recordTileQueued() {
		if (recording) {
			tileQueued++;
		}
	}

	public static synchronized void recordTileBuilt() {
		if (recording) {
			tileBuilt++;
		}
	}

	public static synchronized void recordTileUploaded() {
		if (recording) {
			tileUploaded++;
		}
	}

	public static synchronized void recordTileUploadTick(long nanos, boolean budgetLimited, int waiting) {
		if (recording) {
			tileUploadNanos += nanos;
			tileUploadTicks++;
			if (budgetLimited) {
				tileUploadBudgetTicks++;
			}
			tileUploadWaiting += waiting;
			FrameWork frame = ACTIVE_FRAME.get();
			if (frame != null) {
				frame.tileUploadNanos += nanos;
			}
		}
	}

	public static synchronized List<String> stopAndFormat() {
		if (!recording) {
			return List.of();
		}
		recording = false;
		double seconds = (System.nanoTime() - sampleStartNanos) / 1_000_000_000.0;
		List<String> lines = new ArrayList<>();
		lines.add(String.format(Locale.ROOT, "LOD CPU sample: %.1f seconds", seconds));
		lines.add(String.format(
			Locale.ROOT,
			"Filter both LOD lists: %.1f ms/%d scans (included in prepare timing where run)",
			toMilliseconds(filterNanos),
			filterCalls
		));
		lines.add(String.format(
			Locale.ROOT,
			"Filtered-list cache: %d hits, %d misses",
			filterCacheHits,
			filterCacheMisses
		));
		lines.add(String.format(
			Locale.ROOT,
			"Virtual tile lifecycle: %d requested, %d resident, %d loading, %d blocked, "
				+ "%d blocked-near (nearest %.1f blocks), %d queue-rejected, %d queued, %d built, %d uploaded",
			tileRequested, tileResident, tileLoading, tileAdmissionBlocked, tileNearAdmissionBlocked,
			Double.isFinite(tileNearestBlockedDistance) ? tileNearestBlockedDistance : -1.0, tileQueueRejected,
			tileQueued, tileBuilt, tileUploaded
		));
		lines.add(String.format(
			Locale.ROOT,
			"Virtual tile upload: %.1f ms over %d ticks, %d ticks hit the time budget, avg %.1f finished tiles waiting",
			toMilliseconds(tileUploadNanos), tileUploadTicks, tileUploadBudgetTicks,
			tileUploadTicks == 0 ? 0.0 : tileUploadWaiting / (double) tileUploadTicks
		));
		for (SectionLod lod : SectionLod.values()) {
			Metrics metrics = METRICS.get(lod);
			lines.add(String.format(
				Locale.ROOT,
				"%s: sections %d; prepare excluding filtering %.1f ms/%d calls; render submit %.1f ms/%d calls",
				lod == SectionLod.HIGH_RESOLUTION ? "High" : "Low",
				metrics.sections,
				toMilliseconds(metrics.prepareNanos),
				metrics.prepareCalls,
				toMilliseconds(metrics.drawNanos),
				metrics.drawCalls
			));
		}
		lines.add(String.format(
			Locale.ROOT,
			"Low-atlas animation blends: %.1f ms/%d requests; %d built, %d reused",
			toMilliseconds(animationBlendNanos),
			animationBlendRequests,
			animationBlendBuilds,
			animationBlendRequests - animationBlendBuilds
		));
		lines.add(String.format(
			Locale.ROOT,
			"Near-atlas refresh: %.1f ms/%d calls, peak %.1f ms",
			toMilliseconds(nearRefreshNanos),
			nearRefreshCalls,
			toMilliseconds(nearRefreshPeakNanos)
		));
		lines.add(String.format(
			Locale.ROOT,
			"  Slot pressure (included in refresh): %.1f ms/%d calls, %d evictions",
			toMilliseconds(nearPressureNanos), nearPressureCalls, nearPressureEvictions
		));
		lines.add(String.format(
			Locale.ROOT,
			"  Sparse pages released: %d across %d decommit calls",
			nearDecommittedPages, nearDecommitCalls
		));
		lines.add(String.format(
			Locale.ROOT,
			"Near sprite start: %.1f ms/%d calls, peak %.1f ms; finish/upload: %.1f ms/%d calls, peak %.1f ms",
			toMilliseconds(nearPrepareNanos), nearPrepareCalls, toMilliseconds(nearPreparePeakNanos),
			toMilliseconds(nearUploadNanos), nearUploadCalls, toMilliseconds(nearUploadPeakNanos)
		));
		lines.add(String.format(
			Locale.ROOT,
			"Iris sampler refresh: %.1f ms/%d calls, peak %.1f ms",
			toMilliseconds(irisSamplerRefreshNanos),
			irisSamplerRefreshCalls,
			toMilliseconds(irisSamplerRefreshPeakNanos)
		));
		lines.add(String.format(
			Locale.ROOT,
			"Sodium batch invalidation: %.1f ms/%d calls across %d region clears",
			toMilliseconds(batchClearNanos),
			batchClearCalls,
			batchClearRegions
		));
		appendFrameTiming(lines, seconds);
		appendSlowFrames(lines);
		lines.add("Render-thread timings can include driver waits; they exclude GPU execution and other world-render work.");
		return List.copyOf(lines);
	}

	private static void appendFrameTiming(List<String> lines, double elapsedSeconds) {
		if (FRAME_NANOS.isEmpty()) {
			lines.add("Frame timing: no frames captured");
			return;
		}
		FRAME_NANOS.sort(Comparator.naturalOrder());
		long totalNanos = 0;
		for (long frameNanos : FRAME_NANOS) {
			totalNanos += frameNanos;
		}
		int p95Index = Math.min(FRAME_NANOS.size() - 1, (int) Math.ceil(FRAME_NANOS.size() * 0.95) - 1);
		double averageMillis = toMilliseconds(totalNanos) / FRAME_NANOS.size();
		lines.add(String.format(
			Locale.ROOT,
			"Frame timing: %.1f FPS, avg %.2f ms, p95 %.2f ms, max %.2f ms across %d frames (%.1f s sample)",
			FRAME_NANOS.size() / Math.max(elapsedSeconds, 0.001),
			averageMillis,
			toMilliseconds(FRAME_NANOS.get(p95Index)),
			toMilliseconds(FRAME_NANOS.getLast()),
			FRAME_NANOS.size(),
			elapsedSeconds
		));
	}

	private static double toMilliseconds(long nanos) {
		return nanos / 1_000_000.0;
	}

	private static void appendSlowFrames(List<String> lines) {
		if (SLOW_FRAMES.isEmpty()) {
			lines.add("Slow frames >50 ms: none");
			return;
		}
		lines.add(String.format(
			Locale.ROOT,
			"Slow frames >50 ms: %d captured; top %d shown (component timings may overlap)",
			slowFrameCount, SLOW_FRAMES.size()
		));
		for (SlowFrame frame : SLOW_FRAMES) {
			lines.add(String.format(
				Locale.ROOT,
				"  +%.1f s: %.1f ms; near refresh %.1f, pressure %.1f ms/%d evictions, "
					+ "sprite start %.1f ms, upload %.1f ms, Iris sampler %.1f ms, "
					+ "decommit %d pages/%d calls, batch clear %.1f ms/%d regions, "
					+ "filter %.1f ms, animation %.1f ms, tile upload %.1f ms",
				frame.offsetNanos() / 1_000_000_000.0,
				toMilliseconds(frame.elapsedNanos()),
				toMilliseconds(frame.work().nearRefreshNanos),
				toMilliseconds(frame.work().nearPressureNanos),
				frame.work().nearPressureEvictions,
				toMilliseconds(frame.work().nearPrepareNanos),
				toMilliseconds(frame.work().nearUploadNanos),
				toMilliseconds(frame.work().irisSamplerRefreshNanos),
				frame.work().nearDecommittedPages,
				frame.work().nearDecommitCalls,
				toMilliseconds(frame.work().batchClearNanos),
				frame.work().batchClearRegions,
				toMilliseconds(frame.work().filterNanos),
				toMilliseconds(frame.work().animationBlendNanos),
				toMilliseconds(frame.work().tileUploadNanos)
			));
		}
	}

	private record SlowFrame(long offsetNanos, long elapsedNanos, FrameWork work) {
	}

	private static final class FrameWork {
		private final long startedNanos;
		private long filterNanos;
		private long animationBlendNanos;
		private long nearRefreshNanos;
		private long nearPressureNanos;
		private long nearPressureEvictions;
		private long nearDecommittedPages;
		private long nearDecommitCalls;
		private long nearPrepareNanos;
		private long nearUploadNanos;
		private long tileUploadNanos;
		private long irisSamplerRefreshNanos;
		private long batchClearNanos;
		private long batchClearRegions;

		private FrameWork(long startedNanos) {
			this.startedNanos = startedNanos;
		}
	}

	private static final class Metrics {
		private long sections;
		private long prepareNanos;
		private long prepareCalls;
		private long filterNanosDuringPrepare;
		private long drawNanos;
		private long drawCalls;

		private void reset() {
			sections = 0;
			prepareNanos = 0;
			prepareCalls = 0;
			filterNanosDuringPrepare = 0;
			drawNanos = 0;
			drawCalls = 0;
		}
	}
}
