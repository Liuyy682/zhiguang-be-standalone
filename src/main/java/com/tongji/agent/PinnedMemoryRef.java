package com.tongji.agent;

import java.util.UUID;

public record PinnedMemoryRef(UUID memoryId, int version) {}
