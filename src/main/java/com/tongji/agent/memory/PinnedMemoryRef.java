package com.tongji.agent.memory;

import java.util.UUID;

public record PinnedMemoryRef(UUID memoryId, int version) {}
