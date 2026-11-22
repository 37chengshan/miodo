package dev.pocketagent.appui.mascot

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M13a: whether the cat may be cute, decided on the JVM with a fixed clock and a chosen zone.
 *
 * Every test here is a rule from the table in COMPLETE-PLAN §6. The point of the policy being pure is exactly this:
 * "the global cooldown wins" and "one goodnight per night across midnight" are clock arithmetic, and they belong in
 * a test that can say `22:30` rather than in a device leg that waits for the evening.
 */
class MascotDelightPolicyTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val evening = ZonedDateTime.of(2026, 11, 20, 22, 30, 0, 0, zone).toInstant().toEpochMilli()

    private fun options(
        enabled: Boolean = true,
        foreground: Boolean = true,
        taskRunning: Boolean = false,
        waitingForOwner: Boolean = false,
        inCall: Boolean = false,
        reduceMotion: Boolean = false,
        lowBattery: Boolean = false,
        globalNextAt: Long = 0L,
        nextAt: Map<DelightTrigger, Long> = emptyMap(),
        shownToday: Int = 0,
        shownDay: String = "",
        usedIn: Map<DelightTrigger, String> = emptyMap(),
        installId: String = "install-1",
        sessionId: String = "session-1",
    ) = DelightOptions(
        enabled = enabled,
        foreground = foreground,
        taskRunning = taskRunning,
        waitingForOwner = waitingForOwner,
        inCall = inCall,
        reduceMotion = reduceMotion,
        lowBattery = lowBattery,
        zone = zone,
        installId = installId,
        sessionId = sessionId,
        globalNextAt = globalNextAt,
        nextAt = nextAt,
        shownToday = shownToday,
        shownDay = shownDay,
        usedIn = usedIn,
    )

    private fun choose(
        trigger: DelightTrigger,
        now: Long = evening,
        source: DelightSource = DelightSource.Foreground,
        options: DelightOptions = options(),
    ) = MascotDelightPolicy.choose(DelightEvent(trigger, source), options, now)

    @Test
    fun offAndBusySuppressAllDelights() {
        // The switch first: off is off for every trigger, direct or not.
        DelightTrigger.entries.forEach { trigger ->
            assertNull(
                "the switch is off, so $trigger stays quiet",
                choose(trigger, options = options(enabled = false)),
            )
        }
        // Then the three states where a human is owed the room: a task running, an approval waiting, a call.
        val busy = listOf(
            "task running" to options(taskRunning = true),
            "waiting for approval" to options(waitingForOwner = true),
            "in a call" to options(inCall = true),
            "backgrounded" to options(foreground = false),
            "battery low" to options(lowBattery = true),
        )
        busy.forEach { (what, opts) ->
            DelightTrigger.entries.forEach { trigger ->
                assertNull("$what: $trigger must stay quiet", choose(trigger, options = opts))
            }
        }
    }

    @Test
    fun globalCooldownWinsAcrossTriggers() {
        // Two different triggers, one second apart: the second is refused by the global 30 s even though its own
        // interval (1 h) has never been used — the cooldown belongs to the room, not to the joke.
        val first = choose(DelightTrigger.Meow, now = evening)
        assertNotNull("the first delight plays", first)

        val oneSecondLater = evening + 1_000
        assertNull(
            "the global cooldown is still running",
            choose(DelightTrigger.CatQuestion, now = oneSecondLater, options = options(globalNextAt = evening + 30_000)),
        )
        assertNotNull(
            "and it lifts after 30 s",
            choose(DelightTrigger.CatQuestion, now = evening + 30_001, options = options(globalNextAt = evening + 30_000)),
        )
    }

    @Test
    fun dailyCapCountsOnlyIndirect() {
        // Two indirect delights already shown today: no more indirect ones…
        val today = MascotDelightPolicy.dayKey(evening, zone)
        val capped = options(shownDay = today, shownToday = 2)
        listOf(
            DelightTrigger.SetupDone,
            DelightTrigger.NameSaved,
            DelightTrigger.FirstLiveFrame,
            DelightTrigger.OutfitTry,
            DelightTrigger.MemoryUndo,
            DelightTrigger.OwnerFinished,
        ).forEach { assertNull("$it is indirect and the day is full", choose(it, options = capped)) }

        // …while the owner still talking to the cat is not capped: those are direct, and use their own interval.
        assertNotNull("a direct delight is not part of the daily cap", choose(DelightTrigger.Meow, options = capped))
        // And yesterday's count does not cover today.
        assertNotNull(
            "a new day resets the cap",
            choose(DelightTrigger.MemoryUndo, now = evening + 2 * 24 * 3_600_000L, options = capped),
        )
    }

    @Test
    fun onceEverTriggersFireOnce() {
        val install = "install-1"
        val onceEver = listOf(DelightTrigger.SetupDone, DelightTrigger.NameSaved, DelightTrigger.FirstLiveFrame)
        onceEver.forEach { trigger ->
            val fresh = options(installId = install)
            assertNotNull("$trigger fires on a fresh install", choose(trigger, options = fresh))
            assertNull(
                "$trigger does not fire twice on the same install",
                choose(trigger, options = options(installId = install, usedIn = mapOf(trigger to install))),
            )
            assertNotNull(
                "$trigger may fire again on a re-install",
                choose(
                    trigger,
                    options = options(installId = "install-2", usedIn = mapOf(trigger to install)),
                ),
            )
        }
        // The per-session one is a different window: a new session starts it over.
        val outfit = DelightTrigger.OutfitTry
        assertNotNull("outfit fires in this session", choose(outfit, options = options(sessionId = "s1")))
        assertNull(
            "but not twice in the same session",
            choose(outfit, options = options(sessionId = "s1", usedIn = mapOf(outfit to "s1"))),
        )
        assertNotNull(
            "and a new session is a new window",
            choose(outfit, options = options(sessionId = "s2", usedIn = mapOf(outfit to "s1"))),
        )
    }

    @Test
    fun goodnightOncePerNightAcrossMidnight() {
        // 晚安 at 22:30 belongs to the night of the 20th. 01:30 on the 21st is the same night (the night runs
        // 18:00 → 06:00), and 20:00 on the 21st is the next one.
        val nightKey = MascotDelightPolicy.nightKey(evening, zone)
        assertEquals("2026-11-20", nightKey)
        val lateSameNight = ZonedDateTime.of(2026, 11, 21, 1, 30, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("after midnight is the same night", nightKey, MascotDelightPolicy.nightKey(lateSameNight, zone))

        assertNotNull(
            "the first 晚安 of the night plays",
            choose(DelightTrigger.Goodnight, now = evening, options = options()),
        )
        assertNull(
            "the same night, after midnight: already used",
            choose(
                DelightTrigger.Goodnight,
                now = lateSameNight,
                options = options(usedIn = mapOf(DelightTrigger.Goodnight to nightKey)),
            ),
        )
        val nextEvening = ZonedDateTime.of(2026, 11, 21, 20, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertNotNull(
            "the next night starts over",
            choose(
                DelightTrigger.Goodnight,
                now = nextEvening,
                options = options(usedIn = mapOf(DelightTrigger.Goodnight to nightKey)),
            ),
        )
    }

    @Test
    fun nonForegroundSourcesNeverTrigger() {
        // A delight is the owner's moment with the cat. Everything else is data about the phone, and none of it may
        // make the cat wave: screen content, a message body, a notification, a scheduled task, the model's own
        // words, our speech coming back, an approval (sensitive by definition), and a failure.
        listOf(
            DelightSource.Screen,
            DelightSource.Message,
            DelightSource.Notification,
            DelightSource.Schedule,
            DelightSource.Model,
            DelightSource.TtsEcho,
            DelightSource.Approval,
            DelightSource.Failure,
        ).forEach { source ->
            DelightTrigger.entries.forEach { trigger ->
                assertNull("$trigger must not fire from $source", choose(trigger, source = source))
            }
        }
    }

    @Test
    fun reduceMotionGivesStillVariant() {
        // Reduce motion is not "no delight": it is the same delight, frozen. The policy says so once, so every
        // caller does not have to remember the rule.
        val still = choose(DelightTrigger.Meow, options = options(reduceMotion = true))
        assertNotNull(still)
        assertTrue("reduce motion means a still frame", still!!.still)
        assertEquals(MascotState.Wave, still.mascotState)
        assertEquals(DelightText.Meow, still.text)

        val moving = choose(DelightTrigger.Meow)
        assertNotNull(moving)
        assertTrue("and a normal one animates", !moving!!.still)
    }
}
