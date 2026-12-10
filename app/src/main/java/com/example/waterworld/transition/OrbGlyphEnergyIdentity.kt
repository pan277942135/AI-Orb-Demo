package com.example.waterworld.transition

/**
 * Authoritative count semantics for the production energy-stream draw set.
 *
 * These five numbers are distinct and must not be conflated (this was the G18 contradiction):
 *  - 38 source groups, each producing one source-bound draw instance;
 *  - 1 standalone accent instance (GOLD_FLOW_03), which no source group binds;
 *  - 39 total draw instances (38 source-bound + 1 accent) submitted to glDrawElements;
 *  - 14 distinct authored paths bound by source groups (WATER_MAIN_04 is shared by 8 groups);
 *  - 1 accent path + 14 bound paths = 15 complete unique authored paths.
 *
 * G18 must test the total draw instance count (39) and the complete unique path count (15), while
 * keeping the source-group count (38) as its own G15 gate. Do not lower 39 to 38 to satisfy a gate.
 */
internal object OrbGlyphEnergyIdentity {
    const val SOURCE_GROUPS = 38
    const val SOURCE_BOUND_INSTANCES = 38
    const val ACCENT_INSTANCES = 1
    const val TOTAL_DRAW_INSTANCES: Int = SOURCE_BOUND_INSTANCES + ACCENT_INSTANCES // 39
    const val BOUND_PATHS = 14
    const val ACCENT_PATHS = 1
    const val UNIQUE_PATHS: Int = BOUND_PATHS + ACCENT_PATHS // 15
    const val ACCENT_PATH_ID = "GOLD_FLOW_03"

    init {
        require(TOTAL_DRAW_INSTANCES == 39) { "TOTAL_DRAW_INSTANCES_MUST_BE_39" }
        require(UNIQUE_PATHS == 15) { "UNIQUE_PATHS_MUST_BE_15" }
    }
}
