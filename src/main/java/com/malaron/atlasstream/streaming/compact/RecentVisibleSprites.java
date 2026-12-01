package com.malaron.atlasstream.streaming.compact;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class RecentVisibleSprites<T> {
	private final Map<T, Long> lastSeen = new HashMap<>();

	public Set<T> update(Set<T> visibleNow, long now, long graceNanos) {
		for (T sprite : visibleNow) {
			lastSeen.put(sprite, now);
		}
		lastSeen.entrySet().removeIf(entry -> now - entry.getValue() > graceNanos);
		return Set.copyOf(lastSeen.keySet());
	}
}
