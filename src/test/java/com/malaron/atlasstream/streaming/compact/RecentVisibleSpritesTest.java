package com.malaron.atlasstream.streaming.compact;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RecentVisibleSpritesTest {
	@Test
	void retainsRecentlyVisibleSpritesAndRefreshesTheirGracePeriod() {
		RecentVisibleSprites<String> visibility = new RecentVisibleSprites<>();
		assertEquals(Set.of("shared", "front"), visibility.update(Set.of("shared", "front"), 0, 100));
		assertEquals(Set.of("shared", "front"), visibility.update(Set.of("shared"), 80, 100));
		assertEquals(Set.of("shared"), visibility.update(Set.of(), 101, 100));
		assertEquals(Set.of(), visibility.update(Set.of(), 181, 100));
	}
}
