package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.ParamType
import com.wangzan101.mika.mcp.GadgetPhoneLease
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class GadgetPhoneActionsTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun onlyRegisteredDirectControlIsAnnounced() {
        val calls = mutableListOf<String>()
        val actions = GadgetPhoneActions.specs({ "active" }) { name, _ ->
            calls += name
            json("""{"ok":true,"elements":["secret"],"text":"secret"}""")
        }
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = actions)
        val tap = catalog.find("phone.tap")!!
        assertTrue(tap.writes)
        assertNotNull(catalog.find("phone.wake"))
        assertNotNull(catalog.find("phone.unlock"))
        assertNull(catalog.find("phone.approval_issue"))
        assertNull(catalog.find("phone.run_task"))
        val args = json("""{"request_id":"abcdefgh","x":1,"y":2}""")
        assertEquals(json("""{"ok":true}"""), (tap.handler.run(args) as CommandResult.Ok).payload)
        assertEquals(listOf("phone_tap"), calls)
        assertFalse(catalog.find("phone.reconcile")!!.writes)
        assertTrue(CommandCatalog.registerBytes(catalog, "device", "POCO", "test") < 256 * 1024)
    }

    @Test fun wakeAndUnlockReturnHonestSuccessOrNamedUnavailableReasons() {
        val specs = GadgetPhoneActions.specs(
            { "active" },
            deviceCall = { name ->
                when (name) {
                    "phone.wake" -> json("""{"status":"awake"}""")
                    else -> json("""{"status":"helper_unavailable"}""")
                }
            },
        ) { _, _ -> error("device action must not route through shell helper") }
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = specs)
        assertTrue((catalog.find("phone.wake")!!.handler.run(JsonObject(emptyMap())) as CommandResult.Ok)
            .payload.jsonObject["status"]!!.jsonPrimitive.content == "awake")
        val unavailable = catalog.find("phone.unlock")!!.handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals(ErrorCode.UNAVAILABLE, unavailable.code)
        assertEquals("helper_required_for_credential_unlock", unavailable.detail)
    }

    @Test fun touchOverlaysIsAWriteThatAnswersOnlyTheTwoSettings() {
        // Build 61: Show taps and Pointer location through the helper; the host answers the state read back.
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val specs = GadgetPhoneActions.specs({ "active" }) { name, args ->
            calls += name to args
            json("""{"ok":true,"show_touches":false,"pointer_location":false,"output":"anything else"}""")
        }
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = specs)
        val overlays = catalog.find("phone.touch_overlays")!!
        assertTrue(overlays.writes)
        assertEquals(setOf("show_touches", "pointer_location"), overlays.optional.keys)
        assertTrue(overlays.required.isEmpty())
        assertTrue(overlays.optional.values.all { it.type == ParamType.BOOLEAN })
        val args = json("""{"show_touches":false,"pointer_location":false}""")
        val ok = overlays.handler.run(args) as CommandResult.Ok
        assertEquals(json("""{"ok":true,"show_touches":false,"pointer_location":false}"""), ok.payload)
        assertEquals(listOf("phone_touch_overlays" to args), calls)
        // Not a screen action: no screen to pick, and never a step of a batch.
        assertFalse("screen" in overlays.optional)
        val helperless = GadgetPhoneActions.result("phone.touch_overlays", json("""{"ok":false,"error":"helper_required"}""")) as CommandResult.Err
        assertEquals(ErrorCode.UNAVAILABLE, helperless.code)
        assertEquals("helper_required", helperless.detail)
        val refused = GadgetPhoneActions.result("phone.touch_overlays", json("""{"ok":false,"error":"invalid_arguments"}""")) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, refused.code)
        assertTrue(refused.detail!!, refused.detail!!.startsWith("invalid_arguments: ")) // build 74: explained
        val off = GadgetPhoneActions.result("phone.touch_overlays", json("""{"ok":false,"error":"write_disabled"}""")) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, off.code)
    }

    @Test fun volumeTakesALevelAndAnswersWhatThePhoneNowHas() {
        // Build 61: one call sets the level; the answer is the level read back, the media key answers its action.
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val specs = GadgetPhoneActions.specs({ "active" }) { name, args ->
            calls += name to args
            if (name == "phone_volume") json("""{"ok":true,"level":35,"index":5,"max":15,"muted":false,"secret":"x"}""")
            else json("""{"ok":true,"action":"next"}""")
        }
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = specs)
        val volume = catalog.find("phone.volume")!!
        assertEquals(setOf("request_id"), volume.required.keys)
        assertTrue("level" in volume.optional && "direction" in volume.optional)
        assertEquals(ParamType.INTEGER, volume.optional.getValue("level").type)
        val args = json("""{"level":35,"request_id":"vol-0001"}""")
        assertEquals(json("""{"ok":true,"level":35,"index":5,"max":15,"muted":false}"""), (volume.handler.run(args) as CommandResult.Ok).payload)
        assertEquals("phone_volume" to args, calls.single())
        val media = catalog.find("phone.media")!!
        assertEquals(json("""{"ok":true,"action":"next"}"""),
            (media.handler.run(json("""{"action":"next","request_id":"med-0001"}""")) as CommandResult.Ok).payload)
        val held = GadgetPhoneActions.result("phone.volume", json("""{"ok":false,"error":"volume_not_applied","level":60}""")) as CommandResult.Err
        assertTrue(held.detail!!, held.detail!!.startsWith("volume_not_applied: "))
    }

    @Test fun playSearchIsAnnouncedAndAnswersWhatThePlayerSays() {
        // Build 64: tocar por busca sem tela; a resposta diz se toca, o app, a música, ou o erro do próprio player.
        val specs = GadgetPhoneActions.specs({ "active" }) { _, _ ->
            json("""{"ok":true,"action":"play_search","package":"com.spotify.music","app":"Spotify","playing":false,"state":"error","playerError":"Faça login para usar o Spotify.","secret":"x"}""")
        }
        val media = CommandCatalog.museManus(emptyList(), controlCommands = specs).find("phone.media")!!
        assertEquals(setOf("action", "request_id"), media.required.keys)
        assertTrue("play_search" in media.required.getValue("action").description)
        assertTrue("query" in media.optional && "package" in media.optional)
        assertTrue("play_search" in media.description)
        val answer = (media.handler.run(json("""{"action":"play_search","query":"lofi","request_id":"med-0002"}""")) as CommandResult.Ok).payload.jsonObject
        assertEquals("Faça login para usar o Spotify.", answer["playerError"]!!.jsonPrimitive.content)
        assertEquals("false", answer["playing"]!!.jsonPrimitive.content)
        assertFalse("secret" in answer)
    }

    @Test fun statusCarriesThePhonesPortraitAndSaysToCallItFirst() {
        val specs = GadgetPhoneActions.specs({ "active" }) { _, _ ->
            json("""{"ok":true,"active":true,"device":{"screen":"off","media":[{"package":"app.morphe.android.apps.youtube.music","state":"paused"}]},"secret":"x"}""")
        }
        val status = CommandCatalog.museManus(emptyList(), controlCommands = specs).find("phone.status")!!
        assertTrue("Call it first" in status.description)
        val answer = (status.handler.run(json("{}")) as CommandResult.Ok).payload.jsonObject
        assertEquals("off", answer["device"]!!.jsonObject["screen"]!!.jsonPrimitive.content)
        assertFalse("secret" in answer)
    }

    @Test fun aScreenOnlyTheOwnerHandlesIsALocalGateTheMuseAsksAbout() {
        val err = GadgetPhoneActions.result("phone.open_app", json("""{"ok":false,"error":"app_needs_user","message":"x"}""")) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, err.code)
        assertEquals("app_needs_user", err.detail)
    }

    @Test fun anAppOpenedElsewhereReachesTheMuseOnScreenActionsOnly() {
        val raw = json("""{"ok":true,"opened":{"package":"com.spotify.music","pulledBack":true,"needsUser":true},"hint":"screen text"}""")
        val tap = (GadgetPhoneActions.result("phone.tap", raw) as CommandResult.Ok).payload.jsonObject
        assertEquals("com.spotify.music", tap["opened"]!!.jsonObject["package"]!!.jsonPrimitive.content)
        assertFalse("hint" in tap)
        assertFalse("opened" in (GadgetPhoneActions.result("phone.volume", raw) as CommandResult.Ok).payload.jsonObject)
    }

    @Test fun openingOnTheOwnersScreenCanBeAskedToStay() {
        val specs = GadgetPhoneActions.specs({ "active" }) { _, _ -> json("""{"ok":true}""") }
        val open = CommandCatalog.museManus(emptyList(), controlCommands = specs).find("phone.open_app")!!
        assertEquals(ParamType.BOOLEAN, open.optional.getValue("stay").type)
        assertTrue("app_needs_user" in open.description)
    }

    @Test fun anotherCopyOfTheAppCanBeOpenedByItsUser() {
        var sent: JsonObject? = null
        val specs = GadgetPhoneActions.specs({ "active" }) { _, args -> sent = args; json("""{"ok":true}""") }
        val open = CommandCatalog.museManus(emptyList(), controlCommands = specs).find("phone.open_app")!!
        assertEquals(ParamType.INTEGER, open.optional.getValue("user").type)
        assertTrue("phone.list_apps" in open.description)
        val (checked, problem) = open.checkParams(json("""{"package":"com.whatsapp","request_id":"r","user":999}"""))
        assertEquals(null, problem)
        open.handler.run(checked!!)
        assertEquals("999", sent!!["user"].toString())
    }

    @Test fun mapsNestedFailuresWithoutEchoingPrivateData() {
        fun code(raw: String) = (GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err)
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, code("""{"ok":false,"results":[{"ok":false,"error":"needs_user"}]}""").code)
        assertEquals(ErrorCode.APP_IN_USE_BY_USER, code("""{"ok":false,"error":"wait_timeout","cause":"app_in_use_by_user"}""").code)
        assertEquals("reconcile_request_id", code("""{"ok":false,"error":"delivery_unknown"}""").detail)
        assertEquals("host_error_missing", code("""{"ok":false,"error":"private user content"}""").detail)
    }

    @Test fun aCopyFailureReachesTheMuseWithItsCodeAndAShortExplanation() {
        // Build 68 (diagnosis of 06/12): every dual-apps copy failed as a bare executor_error.
        fun err(raw: String) = GadgetPhoneActions.result("phone.open_app", json(raw)) as CommandResult.Err
        for (code in GadgetPhoneActions.EXPLANATIONS.keys) {
            val e = err("""{"ok":false,"error":"$code","executed":false,"message":"Private Label 42"}""")
            val expected = if (code in GadgetPhoneActions.MISSING_SOMETHING || code in GadgetPhoneActions.CLOSE_REFUSALS || code in GadgetPhoneActions.MAIN_LAUNCH_REFUSALS) ErrorCode.UNAVAILABLE else ErrorCode.EXECUTOR_ERROR
            assertEquals(code, expected, e.code)
            val detail = e.detail!!
            assertTrue(detail, detail.startsWith("$code: "))
            assertTrue(detail, detail.length <= 200)
            assertTrue(detail, detail.all { it.code in 0x20..0x7E && it != '|' })
            // The explanation is fixed text: the host's hint never rides along.
            assertFalse(detail, "Private" in detail)
        }
        // "Something is missing" is unavailable, not an execution error (coordinator, 06/12).
        for (code in listOf("copy_needs_helper", "copy_list_unreadable", "copy_unavailable", "app_closed_helper_lost"))
            assertEquals(code, ErrorCode.UNAVAILABLE, err("""{"ok":false,"error":"$code","executed":false}""").code)
        assertEquals(ErrorCode.EXECUTOR_ERROR, err("""{"ok":false,"error":"copy_not_opened","executed":false}""").code)
        // A code without an explanation still leaves bare; free text leaves no text, but build 80 names
        // the missing code instead of a mute executor_error.
        assertEquals("invalid_commands", err("""{"ok":false,"error":"invalid_commands","executed":false}""").detail)
        assertEquals("host_error_missing", err("""{"ok":false,"error":"Some Private Text","executed":false}""").detail)
        // The link's log keeps only the code of an explained detail.
        val e = err("""{"ok":false,"error":"copy_not_opened","executed":false}""")
        val line = GadgetPhoneActions.failureLine("phone.open_app", e, json("""{"ok":false,"error":"copy_not_opened"}"""))
        assertTrue(line, " detail=copy_not_opened " in "$line ")
        assertFalse(line, "window" in line)
    }

    @Test fun aVersionRefusalTellsTheMuseWhichVersionToOpen() {
        // Build 68 (owner, 06/12): the owner chooses per app which version the agent uses.
        fun err(raw: String) = GadgetPhoneActions.result("phone.open_app", json(raw)) as CommandResult.Err
        val copy = err("""{"ok":false,"error":"main_copy_reserved","executed":false,"useUser":999}""")
        assertEquals(ErrorCode.EXECUTOR_ERROR, copy.code)
        assertTrue(copy.detail!!, copy.detail!!.endsWith("; use user 999"))
        assertTrue(copy.detail!!, copy.detail!!.length <= 200)
        val normal = err("""{"ok":false,"error":"normal_version_chosen","executed":false,"useUser":999}""")
        assertTrue(normal.detail!!, normal.detail!!.startsWith("normal_version_chosen: ") && "without user" in normal.detail!! && "999" !in normal.detail!!)
        // A user that is not a plain number is never written out.
        assertFalse(err("""{"ok":false,"error":"main_copy_reserved","executed":false,"useUser":"x"}""").detail!!.contains("use user"))
    }

    @Test fun screenActionsDeclareTheScreenArgument() {
        val specs = GadgetPhoneActions.specs({ "scope" }) { _, _ -> JsonObject(emptyMap()) }.associateBy { it.name }
        for (name in listOf("phone.open_app", "phone.tap", "phone.type_text", "phone.scroll", "phone.swipe",
            "phone.gesture", "phone.press_key", "phone.press_back", "phone.run_batch")) {
            assertTrue(name, "screen" in specs.getValue(name).optional)
        }
        // Global effects have no screen to pick.
        for (name in listOf("phone.volume", "phone.media")) assertFalse(name, "screen" in specs.getValue(name).optional)
    }

    @Test fun aBlackFrameRefusalKeepsItsNameOnTheWire() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.tap", json(raw)) as CommandResult.Err
        // The host refuses with the stable `needs_user` and names the black frame as the cause; the link says which.
        val black = err("""{"ok":false,"error":"needs_user","cause":"display_capture_unavailable","executed":false}""")
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, black.code)
        assertEquals("display_capture_unavailable", black.detail)
        val batch = (GadgetPhoneActions.result("phone.run_batch",
            json("""{"ok":false,"results":[{"ok":false,"error":"needs_user","cause":"display_capture_unavailable"}]}""")) as CommandResult.Err)
        assertEquals("display_capture_unavailable", batch.detail)
        // A real protected surface still says needs_user.
        assertEquals("needs_user", err("""{"ok":false,"error":"needs_user"}""").detail)
    }

    @Test fun aMissingPreconditionIsAnImmediateUnavailableThatNamesTheReason() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.tap", json(raw)) as CommandResult.Err
        // No session in time: not a slow command. The caller learns it is unavailable, and why.
        val pending = err("""{"ok":false,"error":"wait_timeout","cause":"phone_session_pending"}""")
        assertEquals(ErrorCode.UNAVAILABLE, pending.code)
        assertEquals("phone_session_pending", pending.detail)
        // The host knows what the person can fix.
        val off = err("""{"ok":false,"error":"phone_unavailable","cause":"accessibility_off"}""")
        assertEquals(ErrorCode.UNAVAILABLE, off.code)
        assertEquals("accessibility_off", off.detail)
        // Only fixed lowercase codes reach the caller, never screen content.
        assertNull(err("""{"ok":false,"error":"phone_unavailable","cause":"Private Text 123"}""").detail)
        assertNull(err("""{"ok":false,"error":"phone_unavailable"}""").detail)
        // A key with no app-only route and no helper.
        val key = err("""{"ok":false,"error":"helper_required"}""")
        assertEquals(ErrorCode.UNAVAILABLE, key.code)
        assertEquals("helper_required", key.detail)
        // A genuine slow command is still a timeout.
        assertEquals(ErrorCode.TIMEOUT, err("""{"ok":false,"error":"wait_timeout"}""").code)
    }

    @Test fun aBatchStoppedAfterSuccessfulStepsKeepsItsTopLevelCause() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err
        // Nothing ran yet: the top-level cause wins over an earlier successful step.
        assertEquals(ErrorCode.TIMEOUT, err("""{"ok":false,"error":"wait_timeout","executed":false,"results":[]}""").code)
        // Some steps ran: Muse must reconcile by request_id instead of retrying the batch.
        val partial = err("""{"ok":false,"error":"wait_timeout","executed":true,"completed":1,"results":[{"ok":true}]}""")
        assertEquals(ErrorCode.EXECUTOR_ERROR, partial.code)
        assertEquals("reconcile_request_id", partial.detail)
        val refused = err("""{"ok":false,"completed":1,"results":[{"ok":true},{"ok":false,"error":"app_in_use_by_user"}]}""")
        assertEquals("reconcile_request_id", refused.detail)
    }

    private val batch = """[{"name":"phone.open_app","arguments":{"package":"a.b","cold":true}},{"name":"phone.tap","arguments":{"x":1,"y":2}},{"name":"phone.type_text","arguments":{"text":"hi"}}]"""
    private val internalBatch = """[{"name":"phone_launch_app","arguments":{"package":"a.b","cold":true}},{"name":"phone_tap","arguments":{"x":1,"y":2}},{"name":"phone_type","arguments":{"text":"hi"}}]"""

    private fun recordingCatalog(calls: MutableList<Pair<String, JsonObject>>): CommandCatalog {
        val actions = GadgetPhoneActions.specs({ "active" }) { name, args ->
            calls += name to args
            json("""{"ok":true}""")
        }
        return CommandCatalog.museManus(emptyList(), controlCommands = actions)
    }

    @Test fun aBatchWorksWithTheNamesTheCatalogAnnounces() {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val run = recordingCatalog(calls).find("phone.run_batch")!!
        run.handler.run(json("""{"request_id":"abcdefgh","commands":$batch}"""))
        assertEquals("phone_run", calls.single().first)
        assertEquals(json("""{"request_id":"abcdefgh","commands":$internalBatch}"""), calls.single().second)
    }

    @Test fun aBatchThatAlreadyUsesInternalNamesKeepsWorking() {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        recordingCatalog(calls).find("phone.run_batch")!!.handler.run(json("""{"request_id":"abcdefgh","commands":$internalBatch}"""))
        assertEquals(json("""{"request_id":"abcdefgh","commands":$internalBatch}"""), calls.single().second)
    }

    @Test fun reconcilingABatchSeesTheSameCommandsTheBatchWasRunWith() {
        // The host fingerprints the commands it ran; a reconcile with the caller's own names must match it.
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val catalog = recordingCatalog(calls)
        catalog.find("phone.run_batch")!!.handler.run(json("""{"request_id":"abcdefgh","commands":$batch}"""))
        catalog.find("phone.reconcile")!!.handler.run(json("""{"request_id":"abcdefgh","kind":"batch","commands":$batch}"""))
        assertEquals("phone_reconcile", calls[1].first)
        assertEquals(calls[0].second["commands"], calls[1].second["commands"])
        assertEquals(json("""{"commands":$internalBatch}""")["commands"], calls[1].second["commands"])
        // An action reconcile has no commands and is untouched.
        catalog.find("phone.reconcile")!!.handler.run(json("""{"request_id":"abcdefgh","kind":"action"}"""))
        assertEquals(json("""{"request_id":"abcdefgh","kind":"action"}"""), calls[2].second)
    }

    @Test fun anInvalidBatchIsNamedAsSuchInsteadOfAMuteExecutorError() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err
        val invalid = err("""{"ok":false,"error":"invalid_commands","executed":false}""")
        assertEquals(ErrorCode.EXECUTOR_ERROR, invalid.code)
        assertEquals("invalid_commands", invalid.detail)
        // Any other internal code that used to fall into the silent branch keeps its identity too.
        assertEquals("surface_check_failed", err("""{"ok":false,"error":"surface_check_failed","executed":false}""").detail)
        assertEquals("request_id_required", err("""{"ok":false,"error":"request_id_required","executed":false}""").detail)
        // The failing step of a batch that stopped before anything ran says why.
        assertEquals("ref_not_found", err("""{"ok":false,"completed":0,"results":[{"ok":false,"error":"ref_not_found"}]}""").detail)
    }

    @Test fun openingAnAppDeclaresWhichDisplayReceivesIt() {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val open = recordingCatalog(calls).find("phone.open_app")!!
        val target = open.optional["target"]!!
        assertEquals(ParamType.STRING, target.type)
        assertTrue(target.description.contains("main") && target.description.contains("virtual"))
        assertTrue(open.description.contains("main screen"))
        // The default is still the virtual display, and an explicit main target reaches the host untouched.
        assertTrue(open.description.contains("virtual display"))
        open.handler.run(json("""{"request_id":"abcdefgh","package":"com.whatsapp","target":"main"}"""))
        assertEquals("phone_launch_app", calls.single().first)
        assertEquals("main", calls.single().second["target"]?.jsonPrimitive?.content)
    }

    @Test fun aStaleSnapshotThatSurvivedTheInternalRetriesSaysHowManyWereMade() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.media", json(raw)) as CommandResult.Err
        val retried = err("""{"ok":false,"error":"stale_snapshot","executed":false,"staleRetries":4}""")
        assertEquals(ErrorCode.STALE_SNAPSHOT, retried.code)
        assertEquals("retries_4", retried.detail)
        assertNull(err("""{"ok":false,"error":"stale_snapshot","executed":false}""").detail)
    }

    @Test fun aLocalSurfaceRefusalIsAGateDenialWithAFixedCode() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.tap", json(raw)) as CommandResult.Err
        val denied = err("""{"ok":false,"error":"app_access_denied","gateDenied":true}""")
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, denied.code)
        assertEquals("app_access_denied", denied.detail)
        assertNull(err("""{"ok":false,"error":"Some Private Text","gateDenied":true}""").detail)
    }

    /**
     * Build 51, cold start: no display, no owner, a cold service, then the first opening of a third-party app. Whatever
     * stops that opening before the app reaches the virtual screen is a missing precondition named for the caller:
     * `unavailable` with a fixed reason, never a bare `executor_error`.
     */
    @Test fun aColdOpeningThatNeverReachesTheVirtualScreenIsUnavailableAndNamed() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.open_app", json(raw)) as CommandResult.Err
        val blocked = err("""{"ok":false,"error":"app_not_in_front","executed":false,"cause":"The app did not come to the front. Nothing came to the foreground. Started while Mika's screen was closed; Android may have blocked it (background_launch_blocked)."}""")
        assertEquals(ErrorCode.UNAVAILABLE, blocked.code)
        assertEquals("background_launch_blocked", blocked.detail)
        val slow = err("""{"ok":false,"error":"app_not_in_front","executed":false,"cause":"In the foreground now: some.other.app."}""")
        assertEquals(ErrorCode.UNAVAILABLE, slow.code)
        assertEquals("app_not_in_front", slow.detail)
        val refused = err("""{"ok":false,"error":"launch_failed","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, refused.code)
        assertEquals("launch_failed", refused.detail)
        // Build 94: hint buried in message (ScreenContext, no cause) -> only the allowlisted token survives.
        val buried = err("""{"ok":false,"error":"launch_failed","message":"Could not open. display_refused: com.android.settings user 0 secret text"}""")
        assertEquals("launch_failed: display_refused", buried.detail)
        val buried2 = err("""{"ok":false,"error":"launch_failed","message":"Could not open. start_error: whatever"}""")
        assertEquals("launch_failed: start_error", buried2.detail)
        val free = err("""{"ok":false,"error":"launch_failed","message":"Could not open. some private screen text"}""")
        assertEquals("launch_failed", free.detail)
    }

    /** Build 96: the sanitized build95_trace excerpt rides the detail; free text never does. */
    @Test fun launchFailureDetailCarriesSanitizedBuild95Trace() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.open_app", json(raw)) as CommandResult.Err
        val trace = "build95_trace=build95 start stage=begin display=7 pkg=com.android.settings user=0 displayTrusted=1 | " +
            "build95 start stage=am_settings_action why=direct_result_-92 exit=255 errored=true out=Error: Private Label Text | " +
            "build95 start stage=end code=-92 agentWindowsAfter=[display7:com.secret.bank@0]; note=Some Private Screen Text"
        val e = err("""{"ok":false,"error":"app_not_in_front","executed":false,"cause":"app_not_in_front: In the foreground now: com.other.app.; lastStartNote=com.android.settings user 0 display 7; $trace"}""")
        assertEquals(ErrorCode.UNAVAILABLE, e.code)
        assertTrue(e.detail, e.detail!!.startsWith("app_not_in_front; build95_trace="))
        assertTrue(e.detail, "stage=begin" in e.detail!! && "stage=end" in e.detail!! && "code=-92" in e.detail!!)
        assertTrue(e.detail, "exit=255" in e.detail!! && "errored=true" in e.detail!!)
        assertFalse(e.detail, "Private" in e.detail!!)
        assertFalse(e.detail, "secret" in e.detail!!)
        assertFalse(e.detail, "out=" in e.detail!!)
        // No trace in the raw hint: detail is exactly as before.
        val plain = err("""{"ok":false,"error":"app_not_in_front","executed":false,"cause":"In the foreground now: some.other.app."}""")
        assertEquals("app_not_in_front", plain.detail)
        // Truncation bound.
        val long = GadgetPhoneActions.traceSuffix("build95_trace=" + (1..200).joinToString(" ") { "stage=s$it" })
        assertTrue(long, long.length <= "; build95_trace=".length + 360)
    }

    @Test fun theFirstOpeningOfAColdSessionNamesWhyTheSessionOrTheScreenWasNotThere() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.open_app", json(raw)) as CommandResult.Err
        // No session yet: the maintenance loop had not built it within the wait.
        val pending = err("""{"ok":false,"error":"wait_timeout","cause":"phone_session_pending","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, pending.code); assertEquals("phone_session_pending", pending.detail)
        // The session could not be created, or the system refused the first virtual display.
        val noSession = err("""{"ok":false,"error":"phone_unavailable","cause":"session_create_failed","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, noSession.code); assertEquals("session_create_failed", noSession.detail)
        val noDisplay = err("""{"ok":false,"error":"phone_unavailable","cause":"display_create_refused","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, noDisplay.code); assertEquals("display_create_refused", noDisplay.detail)
        // The session was replaced under the opening (accessibility service rebound after the task was removed).
        val replaced = err("""{"ok":false,"error":"phone_unavailable","cause":"session_replaced","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, replaced.code); assertEquals("session_replaced", replaced.detail)
    }

    @Test fun anOpeningThatStopsInsideABatchAtItsFirstStepIsUnavailableToo() {
        val raw = """{"ok":false,"completed":0,"results":[{"ok":false,"error":"app_not_in_front","executed":false,"cause":"x (background_launch_blocked)."}]}"""
        val e = GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err
        assertEquals(ErrorCode.UNAVAILABLE, e.code)
        assertEquals("background_launch_blocked", e.detail)
    }

    @Test fun theOpeningFailureNeverEchoesScreenTextAndAnUnknownOutcomeStillAsksToReconcile() {
        // The detail is one of two fixed words: free text in the host's hint (the foreground package, screen text) stays out.
        val e = GadgetPhoneActions.result("phone.open_app",
            json("""{"ok":false,"error":"app_not_in_front","cause":"In the foreground now: com.secret.bank (Some Private Text)."}""")) as CommandResult.Err
        assertEquals("app_not_in_front", e.detail)
        // An opening whose delivery is unknown may already have run: that stays a reconcile, not a retryable unavailable.
        val unknown = GadgetPhoneActions.result("phone.open_app",
            json("""{"ok":false,"error":"launch_timeout_unknown","cause":"launch_executor_exception","executed":false,"executionUnknown":true}""")) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, unknown.code)
        assertEquals("reconcile_request_id", unknown.detail)
    }

    @Test fun controlScopeFollowsTheRegistrationNotTheSession() {
        val lease = GadgetPhoneLease("device", "host", "a", "vm")
        assertNull(lease.scope())
        lease.connected = true
        val live = lease.scope()
        assertNotNull(live)
        assertEquals(live, lease.scope())
        lease.connected = false
        assertNull(lease.scope())
        assertNotEquals(live, GadgetPhoneLease("device", "host", "a", "vm").apply { connected = true }.scope())
    }

    @Test fun journalOwnerIsStableButPermissionIsPerRegistration() {
        fun lease(account: String, vm: String) = GadgetPhoneLease("device", "host", account, vm)
        val first = lease("a", "vm")
        val reconnect = lease("a", "vm")
        first.connected = true
        assertFalse(reconnect.connected)
        assertEquals(first.owner, reconnect.owner)
        assertNotEquals(first.owner, lease("a", "other").owner)
        assertNotEquals(first.owner, lease("b", "vm").owner)
    }

    @Test fun failureLineCarriesTheHostStageAndShellFacts() {
        val raw = json("""{"ok":false,"error":"phone_unavailable","cause":"display_create_refused","stage":"create","shell":"in_app","kind":"display_refused_security","rung":"reserve","set":4}""")
        val err = GadgetPhoneActions.result("phone.open_app", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.open_app", err, raw)
        assertTrue(line, line.contains("raw=phone_unavailable"))
        assertTrue(line, line.contains("cause=display_create_refused"))
        assertTrue(line, line.contains("stage=create"))
        assertTrue(line, line.contains("shell=in_app"))
        assertTrue(line, line.contains("kind=display_refused_security"))
        assertTrue(line, line.contains("rung=reserve"))
        assertTrue(line, line.contains("set=4"))
    }

    @Test fun failureLineNamesTheSilentBackgroundBlock() {
        val raw = json("""{"ok":false,"error":"app_not_in_front","message":"Nothing came to the foreground. Started while Mika's screen was closed; Android may have blocked it (background_launch_blocked)."}""")
        val err = GadgetPhoneActions.result("phone.open_app", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.open_app", err, raw)
        assertTrue(line, line.contains("stage=arrive"))
        assertTrue(line, line.contains("cause=background_start_permission_off"))
        assertTrue(line, line.contains("front=none"))
        assertTrue(line, line.contains("bal=1"))
    }

    @Test fun failureLineDerivesStageWhenTheHostSentNone() {
        val create = json("""{"ok":false,"error":"phone_unavailable","cause":"display_create_refused"}""")
        val createErr = GadgetPhoneActions.result("phone.open_app", create) as CommandResult.Err
        assertTrue(GadgetPhoneActions.failureLine("phone.open_app", createErr, create).contains("stage=create"))
        val session = json("""{"ok":false,"error":"phone_unavailable","cause":"session_replaced"}""")
        val sessionErr = GadgetPhoneActions.result("phone.open_app", session) as CommandResult.Err
        assertTrue(GadgetPhoneActions.failureLine("phone.open_app", sessionErr, session).contains("stage=session"))
        val launch = json("""{"ok":false,"error":"launch_failed"}""")
        val launchErr = GadgetPhoneActions.result("phone.open_app", launch) as CommandResult.Err
        assertTrue(GadgetPhoneActions.failureLine("phone.open_app", launchErr, launch).contains("stage=launch"))
    }

    @Test fun failureLineCarriesTheBuild57HandsFacts() {
        val raw = json("""{"ok":false,"error":"launch_failed","cause":"helper_absent","stage":"helper","shell":"in_app","hands":"parciais","need":"trusted_display","display_mode":"app_owned","message":"Opening a new app needs the helper."}""")
        val err = GadgetPhoneActions.result("phone.open_app", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.open_app", err, raw)
        assertTrue(line, line.contains("cause=helper_absent"))
        assertTrue(line, line.contains("stage=helper"))
        assertTrue(line, line.contains("hands=parciais"))
        assertTrue(line, line.contains("need=trusted_display"))
        assertTrue(line, line.contains("display_mode=app_owned"))
    }

    @Test fun failureLineNamesTheFallbackScreenWhenTheAppScreenRefusedTheOpening() {
        val raw = json("""{"ok":false,"error":"app_not_in_front","stage":"arrive","shell":"routed","hands":"completas","display_mode":"helper_owned"}""")
        val err = GadgetPhoneActions.result("phone.open_app", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.open_app", err, raw)
        assertTrue(line, line.contains("hands=completas"))
        assertTrue(line, line.contains("display_mode=helper_owned"))
    }

    @Test fun failureLineDropsFactsOutsideTheVocabulary() {
        val raw = json("""{"ok":false,"error":"launch_failed","hands":"Parciais: com.secret.App/.Main","need":"has spaces","display_mode":"x y","cause":"Bad Cause"}""")
        val err = GadgetPhoneActions.result("phone.open_app", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.open_app", err, raw)
        assertFalse(line, line.contains("secret"))
        assertFalse(line, line.contains("hands="))
        assertFalse(line, line.contains("need="))
        assertFalse(line, line.contains("display_mode="))
        assertFalse(line, line.contains("cause="))
    }

    @Test fun closeAppIsAWriteThatClosesOneAppAndAnswersWhatIsLeft() {
        // Build 74 (owner, 09/12): close only YT Music; the session and the other windows stay.
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val spec = GadgetPhoneActions.closeAppSpec({ "active" }) { name, args ->
            calls += name to args
            json("""{"ok":true,"closed":true,"package":"app.morphe.android.apps.youtube.music","tasksClosed":1,"verified":true,
                "media":"stopped","forceStopped":true,"active":true,"agentWindows":[{"package":"com.miui.calculator"}],
                "mainScreenUnchanged":true,"title":"private"}""")
        }
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = GadgetPhoneActions.specs({ "active" }) { _, _ -> json("{}") },
            extraCommands = listOf(spec))
        val close = catalog.find("phone.close_app")!!
        assertTrue(close.writes)
        assertEquals(setOf("package", "request_id"), close.required.keys)
        assertEquals(setOf("user", "force_stop"), close.optional.keys)
        assertEquals(ParamType.INTEGER, close.optional["user"]!!.type)
        assertEquals(ParamType.BOOLEAN, close.optional["force_stop"]!!.type)
        val args = json("""{"package":"app.morphe.android.apps.youtube.music","request_id":"close-ytm-1"}""")
        val ok = (close.handler.run(args) as CommandResult.Ok).payload.jsonObject
        assertEquals(listOf("phone_close_app" to args), calls)
        assertEquals("stopped", ok["media"]!!.jsonPrimitive.content)
        assertFalse("title" in ok) // only the fixed fields leave
        assertTrue(CommandCatalog.registerBytes(catalog, "device", "POCO", "test") < 256 * 1024)
    }

    @Test fun closeAppRefusalsCarryTheReasonAndTheNextStep() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.close_app", json(raw)) as CommandResult.Err
        val absent = err("""{"ok":false,"error":"app_not_in_agent_windows","executed":false}""")
        assertEquals(ErrorCode.UNAVAILABLE, absent.code)
        assertTrue(absent.detail!!, absent.detail!!.startsWith("app_not_in_agent_windows: ") && "phone.status" in absent.detail!!)
        val left = err("""{"ok":false,"error":"app_not_closed"}""")
        assertTrue(left.detail!!, left.detail!!.startsWith("app_not_closed: "))
        assertEquals(ErrorCode.UNAVAILABLE, err("""{"ok":false,"error":"session_not_found","executed":false}""").code)
        assertEquals("reconcile_request_id", err("""{"ok":false,"error":"delivery_unknown","executed":false}""").detail)
    }

    @Test fun recentsIsAllowedAndAnUnknownKeyExplainsInvalidKey() {
        val e = GadgetPhoneActions.result("phone.press_key", json("""{"ok":false,"error":"invalid_key","executed":false}""")) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, e.code)
        assertTrue(e.detail!!, e.detail!!.startsWith("invalid_key: ") && "KEYCODE_APP_SWITCH" in e.detail!!)
        val press = GadgetPhoneActions.specs({ "active" }) { _, _ -> json("""{"ok":true}""") }
            .first { it.name == "phone.press_key" }
        assertTrue(press.description, "Recents (KEYCODE_APP_SWITCH) is allowed in your window" in press.description)
        assertTrue(press.description, "no_recents_in_agent_window" !in press.description)
    }

    @Test fun keyAndActionFailuresAreNamedNotBareExecutorError() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.press_key", json(raw)) as CommandResult.Err
        for (code in listOf("invalid_key", "key_not_allowed", "key_injection_failed", "action_failed", "action_failed_inject_key")) {
            val e = err("""{"ok":false,"error":"$code","executed":false}""")
            assertTrue(code, e.detail!!.startsWith("$code: ") && e.detail!!.length > code.length + 10)
        }
        assertTrue(err("""{"ok":false,"error":"invalid_key","executed":false}""").detail!!.contains("recents"))
        val press = GadgetPhoneActions.specs({ "active" }) { _, _ -> json("""{"ok":true}""") }
            .first { it.name == "phone.press_key" }
        assertTrue(press.description, "home, recents, back, enter, escape and tab" in press.description)
    }

    @Test fun pressKeyTargetMainTranslatesToScreenMain() {
        val t = GadgetPhoneActions.translate("phone.press_key", json("""{"key":"KEYCODE_HOME","target":"main"}"""))
        assertEquals("main", (t["screen"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse("target" in t)
        val v = GadgetPhoneActions.translate("phone.press_key", json("""{"key":"home","target":"virtual"}"""))
        assertEquals("agent", (v["screen"] as kotlinx.serialization.json.JsonPrimitive).content)
        var sent: JsonObject? = null
        val press = GadgetPhoneActions.specs({ "active" }) { _, args -> sent = args; json("""{"ok":true}""") }
            .first { it.name == "phone.press_key" }
        assertTrue("target" in press.optional && "screen" in press.optional)
        press.handler.run(json("""{"key":"KEYCODE_HOME","target":"main","request_id":"r1"}"""))
        assertEquals("main", (sent!!["screen"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test fun swipeScrollSpecsExposeDirectionDistanceDurationAndTarget() {
        val sent = ArrayList<Pair<String, JsonObject>>()
        val specs = GadgetPhoneActions.specs({ "active" }) { name, args -> sent += name to args; json("""{"ok":true}""") }
        val swipe = specs.first { it.name == "phone.swipe" }
        val scroll = specs.first { it.name == "phone.scroll" }
        for (k in listOf("direction", "distance", "x", "y", "durationMs", "duration_ms", "target", "screen"))
            assertTrue("swipe $k", k in swipe.optional)
        for (k in listOf("distance", "durationMs", "duration_ms", "target", "screen"))
            assertTrue("scroll $k", k in scroll.optional)
        swipe.handler.run(json("""{"request_id":"s1","direction":"up","distance":600,"duration_ms":250,"target":"main"}"""))
        scroll.handler.run(json("""{"request_id":"s2","direction":"down","distance":450,"durationMs":300,"target":"virtual"}"""))
        assertEquals("phone_swipe", sent[0].first)
        assertEquals("main", sent[0].second["screen"]!!.jsonPrimitive.content)
        assertFalse("target" in sent[0].second)
        assertEquals("phone_scroll", sent[1].first)
        assertEquals("agent", sent[1].second["screen"]!!.jsonPrimitive.content)
    }

    @Test fun cancelSaysTheAppsItLeftPlayingAndCanCloseThem() {
        val catalog = CommandCatalog.museManus(emptyList(), controlCommands = GadgetPhoneActions.specs({ "active" }) { _, _ ->
            json("""{"ok":true,"closed":true,"cancelledIntents":0,"stillPlaying":[{"package":"app.morphe.android.apps.youtube.music"}]}""")
        })
        val cancel = catalog.find("phone.cancel")!!
        assertEquals(setOf("close_apps"), cancel.optional.keys)
        assertTrue("phone.close_app" in cancel.description && "stillPlaying" in cancel.description)
        val ok = (cancel.handler.run(JsonObject(emptyMap())) as CommandResult.Ok).payload.jsonObject
        assertEquals(1, ok["stillPlaying"]!!.jsonArray.size)
    }

    // Build 80 (FAILED nunca mudo): um teste por furo do diagnóstico.

    @Test fun failureLineAlwaysNamesEtapaAndMotivoForTapMacroAndBatch() {
        fun line(name: String, raw: String): String {
            val r = json(raw)
            return GadgetPhoneActions.failureLine(name, GadgetPhoneActions.result(name, r) as CommandResult.Err, r)
        }
        // Toque avulso e passo de macro passam pela mesma linha (GadgetPhoneMacroDevice.act).
        assertTrue(line("phone.tap", """{"ok":false,"error":"ref_not_found","executed":false}""")
            .endsWith("etapa=tap motivo=ref_not_found"))
        assertTrue(line("phone.run_batch",
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"window_check_failed"}]}""")
            .endsWith("etapa=run_batch motivo=window_check_failed"))
        // Sem código do host: o motivo nomeia a ausência (host_error_missing), nunca fica mudo.
        assertTrue(line("phone.tap", """{"ok":false,"executed":false}""")
            .endsWith("etapa=tap motivo=host_error_missing"))
        // Nem detail utilizável: aí sim, sem_motivo_registrado.
        val bare = GadgetPhoneActions.failureLine("phone.tap",
            CommandResult.Err(ErrorCode.UNAVAILABLE), json("""{"ok":false}"""))
        assertTrue(bare, bare.endsWith("etapa=tap motivo=sem_motivo_registrado"))
    }

    @Test fun failureLineNeverLeaksTokenEmailOrScreenTextAsMotivo() {
        val raw = json("""{"ok":false,"error":"token=sk-1234567890abcdef","executed":false,""" +
            """"message":"Saldo de alguem@exemplo.com Bearer abcdef1234567890"}""")
        val err = GadgetPhoneActions.result("phone.tap", raw) as CommandResult.Err
        val line = GadgetPhoneActions.failureLine("phone.tap", err, raw)
        assertTrue(line, line.endsWith("etapa=tap motivo=host_error_missing"))
        assertFalse(line, "sk-" in line)
        assertFalse(line, "@" in line)
        assertFalse(line, "Saldo" in line)
        assertEquals("host_error_missing", err.detail)
    }

    @Test fun aCodeWithDigitsSurvivesAsDetailAndMotivo() {
        val raw = json("""{"ok":false,"error":"http_500","executed":false}""")
        val err = GadgetPhoneActions.result("phone.tap", raw) as CommandResult.Err
        assertEquals("http_500", err.detail)
        assertTrue(GadgetPhoneActions.failureLine("phone.tap", err, raw).endsWith("motivo=http_500"))
    }

    @Test fun operationFailedKeepsOnlyTheExceptionClass() {
        val raw = json("""{"ok":false,"error":"operation_failed:IllegalStateException","cause":"IllegalStateException","executed":false}""")
        val err = GadgetPhoneActions.result("phone.tap", raw) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, err.code)
        assertEquals("operation_failed:IllegalStateException", err.detail)
        val line = GadgetPhoneActions.failureLine("phone.tap", err, raw)
        assertTrue(line, line.contains("cause=IllegalStateException"))
        assertTrue(line, line.endsWith("etapa=tap motivo=operation_failed:IllegalStateException"))
    }

    @Test fun anExecutedButFailedBatchStepKeepsTheReconcile() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err
        // Crítico B5: passo executado-e-falhou (gesto pode ter caído) com zero sucessos não
        // pode virar erro comum — repetir o batch executaria o passo de novo.
        assertEquals("reconcile_request_id", err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"action_failed_gesture"}]}""").detail)
        assertEquals("reconcile_request_id", err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"operation_failed:IllegalStateException","cause":"IllegalStateException"}]}""").detail)
        // Só o comprovadamente não-executado suprime: executed=false, gate, stale/ref.
        assertEquals("window_check_failed", err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"window_check_failed","executed":false}]}""").detail)
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"needs_user","gateDenied":true}]}""").code)
        assertEquals(ErrorCode.STALE_SNAPSHOT, err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"stale_snapshot","executed":false}]}""").code)
        assertEquals("ref_expired", err(
            """{"ok":false,"completed":0,"results":[{"ok":false,"error":"ref_expired"}]}""").detail)
    }

    @Test fun hostThrowLineMotivoIsOnlyTheExceptionClass() {
        // Crítico B4: a mensagem da exceção (pode ecoar tela/token) não entra no motivo novo.
        val notes = mutableListOf<String>()
        val specs = GadgetPhoneActions.specs({ "active" }, note = { notes += it }) { _, _ ->
            throw IllegalStateException("Saldo secreto da tela")
        }
        val tap = CommandCatalog.museManus(emptyList(), controlCommands = specs).find("phone.tap")!!
        try {
            tap.handler.run(json("""{"request_id":"abcdefgh","x":1,"y":2}"""))
            fail("devia relançar")
        } catch (e: IllegalStateException) {
            assertEquals("Saldo secreto da tela", e.message)
        }
        val line = notes.single()
        assertTrue(line, line.endsWith("etapa=host motivo=IllegalStateException"))
        assertFalse(line, "motivo=IllegalStateException:" in line)
    }

    @Test fun anInflatedBatchCompletedDoesNotForceReconcileWhenNothingRan() {
        fun err(raw: String) = GadgetPhoneActions.result("phone.run_batch", json(raw)) as CommandResult.Err
        // Host antigo contava o passo que falhou: completed=1 com zero sucessos não é reconcile, é o erro do passo.
        val first = err("""{"ok":false,"completed":1,"results":[{"ok":false,"error":"ref_not_found"}]}""")
        assertEquals("ref_not_found", first.detail)
        // Sucesso de verdade antes da falha continua reconcile.
        val partial = err("""{"ok":false,"completed":2,"results":[{"ok":true},{"ok":false,"error":"ref_not_found"}]}""")
        assertEquals("reconcile_request_id", partial.detail)
    }
}
