package com.tongji.agent;

import java.util.List;

public record MemorySnapshot(long authorizationVersion, List<PinnedMemoryRef> items) {
    public MemorySnapshot { items = List.copyOf(items); }
}
