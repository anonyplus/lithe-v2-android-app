package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.engine.levelsForGroupVolume
import org.junit.Assert.assertEquals
import org.junit.Test

class GroupVolumeTest {
    @Test fun reachesExactMinimumAndMaximumForUnevenRooms() {
        val levels = mapOf("one" to .1f, "two" to .7f)
        assertEquals(mapOf("one" to 0f, "two" to 0f), levelsForGroupVolume(levels, 0f))
        assertEquals(mapOf("one" to 1f, "two" to 1f), levelsForGroupVolume(levels, 1f))
    }

    @Test fun followsAbsoluteTargetWhenOneRoomSaturates() {
        val levels = mapOf("one" to 0f, "two" to 1f)
        val louder = levelsForGroupVolume(levels, .75f)
        assertEquals(.5f, louder.getValue("one"), .00001f)
        assertEquals(1f, louder.getValue("two"), .00001f)
        val quieter = levelsForGroupVolume(levels, .25f)
        assertEquals(0f, quieter.getValue("one"), .00001f)
        assertEquals(.5f, quieter.getValue("two"), .00001f)
    }

    @Test fun preservesRelativeLevelsWhenThereIsHeadroom() {
        val levels = mapOf("one" to .25f, "two" to .5f, "three" to .75f)
        val targets = levelsForGroupVolume(levels, .65f)
        assertEquals(.65, targets.values.average(), .00001)
        assertEquals(.5f, targets.getValue("three") - targets.getValue("one"), .00001f)
        assertEquals(emptyMap<String, Float>(), levelsForGroupVolume(emptyMap(), .5f))
    }
}
