package com.malaron.atlasstream.client.diagnostics;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LodPerformanceStatsTest {
	@Test
	void reportsSubsystemWorkForSlowFrames() {
		LodPerformanceStats.start();
		LodPerformanceStats.beginFrame();
		LodPerformanceStats.recordNearUpload(100_000_000L);
		LodPerformanceStats.recordFrame(150_000_000L);

		List<String> report = LodPerformanceStats.stopAndFormat();

		assertTrue(report.stream().anyMatch(line -> line.contains("Slow frames >50 ms: 1 captured")));
		assertTrue(report.stream().anyMatch(line -> line.contains("+0.0 s:")));
		assertTrue(report.stream().anyMatch(line -> line.contains("upload 100.0 ms")));
	}
}
