package dev.parthd.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Frames a broken or hostile peer could send. None of them is a valid [Frame]. */
internal val MALFORMED_FRAMES = listOf(
    "",
    "not json",
    "{}",
    "[1,2]",
    "\"text\"",
    """{"type":null}""",
    """{"type":"bogus"}""",
    """{"type":"request","method":"daemon.request_permission"}""",
    """{"type":"request","id":"r1"}""",
    """{"type":"notification"}""",
    """{"type":"response","id":"r1","error":{"code":"x"}}""",
)

/**
 * Decodes every captured frame: the relay proxy captures and the live session recording. No frame
 * may throw, and a few of them must decode to exact literal values.
 */
class FrameDecodeTest {
    private val fixtureDir = File(System.getProperty("fixtureDir", "src/test/resources/frames"))

    private data class CapturedFrame(val direction: String, val atMillis: Long, val frame: Frame)

    private fun loadFixtures(): Map<String, List<CapturedFrame>> {
        val files = fixtureDir.listFiles { f -> f.extension == "jsonl" }?.sorted().orEmpty()
        assertTrue("no frame fixtures in $fixtureDir", files.isNotEmpty())
        return files.associate { file ->
            file.nameWithoutExtension to file.readLines().map { line ->
                val record = FrameCodec.json.parseToJsonElement(line).jsonObject
                CapturedFrame(
                    direction = record.getValue("dir").jsonPrimitive.content,
                    atMillis = record.getValue("t").jsonPrimitive.content.toLong(),
                    frame = FrameCodec.decode(record.getValue("m").jsonPrimitive.content),
                )
            }
        }
    }

    @Test
    fun everyFixtureFrameDecodes() {
        val fixtures = this.fixtures
        assertTrue(fixtures.size >= 3)
        for ((name, frames) in fixtures) {
            assertTrue("$name is empty", frames.isNotEmpty())
            for (captured in frames) {
                when (val frame = captured.frame) {
                    is Frame.Notification -> SessionEvent.fromNotification(frame)
                    else -> Unit
                }
            }
        }
        // The relay captures carry a full turn each; the live one carries three.
        assertTrue(fixtures.getValue("live-session").size > 100)
    }

    @Test
    fun defaultSettingsReportGlmFlash() {
        val response = framesOf("live-session")
            .filterIsInstance<Frame.Response>()
            .first { it.result?.jsonObject?.containsKey("modelId") == true && it.result.jsonObject.containsKey("reasoningEffort") }

        val settings = FrameCodec.json.decodeFromJsonElement(DefaultSettings.serializer(), response.result!!)
        assertEquals("glm-5.3-flash", settings.modelId)
        assertEquals("high", settings.reasoningEffort)
    }

    @Test
    fun permissionRequestHasTheYesAllowOption() {
        val request = allFrames()
            .filterIsInstance<Frame.Request>()
            .first { it.method == ServerMethods.REQUEST_PERMISSION }
        val decoded = FrameCodec.json.decodeFromJsonElement(
            PermissionRequest.serializer(),
            JsonObject(request.params.orEmpty() + ("requestId" to JsonPrimitive(request.id))),
        )

        assertTrue(decoded.toolUses.isNotEmpty())
        assertEquals(NonBlankString("Yes, allow"), decoded.options.first().label)
        assertEquals(NonBlankString("proceed_once"), decoded.options.first().value)
        assertEquals(NonBlankString("cancel"), decoded.options.last().value)
    }

    @Test
    fun anOptionWithoutALabelStillDecodes() {
        val decoded = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """{"sessionId":"s1","requestId":"r1","options":[{"label":"Yes","value":"proceed_once"},{"value":"proceed_always"}],"toolUses":[]}""",
        )
        assertEquals(listOf(NonBlankString("Yes"), null), decoded.options.map { it.label })
    }

    @Test
    fun aModelWithoutAVariantBadgeAndASkillWithoutContentStillDecode() {
        val bare = FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":"X"}""")
        assertEquals(null, bare.variantBadge)
        val badged = FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":"X","variantBadge":"Flash"}""")
        assertEquals(NonBlankString("Flash"), badged.variantBadge)
        assertEquals(null, FrameCodec.json.decodeFromString(SkillInfo.serializer(), """{"name":"review"}""").content)
        assertEquals(NonBlankString("# Review"), FrameCodec.json.decodeFromString(SkillInfo.serializer(), """{"name":"review","content":"# Review"}""").content)
    }

    @Test
    fun aRecordedModelListCarriesTheBadgeMultipliersAndImageSupport() {
        val response = framesOf("list-models-0.243").filterIsInstance<Frame.Response>().single()
        val models = FrameCodec.json.decodeFromJsonElement(ListModelsResult.serializer(), response.result!!).models.associateBy { it.id }

        assertEquals(69, models.size)
        assertEquals(listOf("gemini-4-argon", "nemotron-3.5-super", "muse-spark-open", "muse-spark-1.2"), models.values.filter { it.isNew }.map { it.id })
        val argon = models.getValue("gemini-4-argon")
        assertEquals(0.8, argon.tokenMultiplier!!, 0.0)
        assertEquals(NonBlankString("50% off"), argon.promoLabel)
        assertEquals(2.0, models.getValue("claude-opus-5").tokenMultiplier!!, 0.0)
        assertEquals(null, models.getValue("claude-opus-5").promoLabel)
        assertEquals(9, models.values.count { it.noImageSupport })
        assertTrue(models.getValue("glm-5.3").noImageSupport)
        assertEquals(42, models.values.count { it.supportsPDFs })
        assertEquals(false, models.getValue("glm-5.3-flash").supportsPDFs)
        assertTrue(models.getValue("claude-haiku-5-5").supportsPDFs)
        assertEquals(listOf(false), models.values.filter { it.isCustom }.map { it.supportsPDFs }.distinct())
        assertEquals(listOf(null), models.values.filter { it.isCustom }.map { it.tokenMultiplier }.distinct())
    }

    @Test
    fun aModelWithoutTheNewFieldsAndDefaultsWithLegacyOverridesDecode() {
        val bare = FrameCodec.json.decodeFromString(ModelInfo.serializer(), """{"id":"x","displayName":"X"}""")
        assertEquals(false, bare.isNew)
        assertEquals(null, bare.tokenMultiplier)
        assertEquals(false, bare.noImageSupport)
        assertEquals(false, bare.supportsPDFs)
        assertEquals(emptyList<String>(), FrameCodec.json.decodeFromString(DefaultSettings.serializer(), "{}").legacyModelOverrides)
        val kept = FrameCodec.json.decodeFromString(DefaultSettings.serializer(), """{"modelId":"glm-5.3-flash","legacyModelOverrides":["claude-opus-5"]}""")
        assertEquals(listOf("claude-opus-5"), kept.legacyModelOverrides)
    }

    @Test
    fun aRecordedDefaultsWriteAnswerAndItsParamsKeepOnlyTheFieldSet() {
        // Trimmed from droid 1.17.2's answer to {"autonomyLevel":"low"}.
        val answer = FrameCodec.json.decodeFromString(
            UpdateSessionDefaultsResult.serializer(),
            """{"success":true,"defaults":{"autonomyMode":"auto-low","interactionMode":"auto","autonomyLevel":"low","availableAutonomyLevels":["off","low","medium","high"],
               "modelId":"glm-5.3-flash","reasoningEffort":"low","newSessionModelId":"glm-5.3-flash","compactionTokenLimit":300000,
               "management":{"modelId":{"disabled":false,"source":null},"reasoningEffort":{"disabled":false,"source":"builtin"},"autonomyLevel":{"disabled":true,"source":"org"},"cloudSessionSync":{"disabled":true,"source":"org"}}}}""",
        )
        assertEquals("low", answer.defaults?.autonomyLevel)
        assertEquals("glm-5.3-flash", answer.defaults?.modelId)
        assertEquals(Managed(disabled = true, source = "org"), answer.defaults?.management?.autonomyLevel)
        assertEquals(false, answer.defaults?.management?.reasoningEffort?.disabled)
        assertEquals(null, FrameCodec.json.decodeFromString(UpdateSessionDefaultsResult.serializer(), "{}").defaults)
        assertEquals(
            """{"autonomyLevel":"low"}""",
            FrameCodec.json.encodeToString(UpdateSessionDefaultsParams.serializer(), UpdateSessionDefaultsParams(autonomyLevel = "low")),
        )
    }

    @Test
    fun scriptConfirmationDecodesItsCallsAndSkipsAMalformedOne() {
        val decoded = FrameCodec.json.decodeFromString(
            PermissionRequest.serializer(),
            """
            {"sessionId":"s1","requestId":"r1","options":[],"toolUses":[
              {"toolUse":{"id":"t1","name":"Script","input":{}},"confirmationType":"script",
               "details":{"type":"script","impactLevel":"medium","calls":[
                 {"toolName":"Execute","toolInput":{"command":"ls"},"confirmation":{"type":"exec","command":"ls","impactLevel":"low"}},
                 {"toolName":"Edit","toolInput":"not an object","confirmation":{"filePath":"a.kt"}}
               ]}},
              {"toolUse":{"id":"t2","name":"Execute","input":{}},"confirmationType":"droid_shield_violation",
               "details":{"type":"droid_shield_violation","command":"git push","reason":"Secret in diff"}}
            ]}
            """.trimIndent(),
        )

        val calls = decoded.toolUses.first().details!!.calls
        assertEquals(listOf(NonBlankString("Execute"), NonBlankString("Edit")), calls.map { it.toolName })
        assertEquals("exec", calls.first().confirmation?.type)
        assertEquals("", calls.last().confirmation?.type)
        assertEquals(ToolConfirmation.DROID_SHIELD, decoded.toolUses.last().confirmationType)
        assertEquals(NonBlankString("Secret in diff"), decoded.toolUses.last().details?.reason)
    }

    @Test
    fun workingStateChangeDecodesToItsTypedCase() {
        val events = allNotifications().mapNotNull { SessionEvent.fromNotification(it) }
        val working = events.filterIsInstance<SessionEvent.WorkingStateChanged>()

        assertTrue(working.isNotEmpty())
        assertEquals("streaming_assistant_message", working.first().newState)
        assertTrue(working.any { it.newState == "idle" })
        assertTrue(working.all { it.sessionId.isNotEmpty() })
    }

    /** Frames droid 1.7.1 sent for a Stop that drained one message and for a message whose photo it could not prepare. */
    @Test
    fun aRecordedDrainAndHandBackDecodeWithTheirRequestIds() {
        fun event(text: String) = SessionEvent.fromNotification(FrameCodec.decode(text) as Frame.Notification)
        val stop = event(
            """{"type":"notification","jsonrpc":"2.0","method":"daemon.session_notification","params":{"sessionId":"s1","notification":{"type":"queued_messages_discarded",""" +
                """"messages":[{"requestId":"3c0e61e7","text":"Queued while the sleep runs"}],"drainedRequestIds":["3c0e61e7"],"text":"Queued while the sleep runs","requestId":"3c0e61e7"}}}""",
        ) as SessionEvent.QueuedMessagesDiscarded
        assertEquals(listOf("3c0e61e7"), stop.drained)
        assertEquals(listOf(SessionEvent.DiscardedMessage("3c0e61e7", "Queued while the sleep runs")), stop.handedBack)

        val handedBack = event(
            """{"type":"notification","jsonrpc":"2.0","method":"daemon.session_notification","params":{"sessionId":"s1","notification":{"type":"queued_message_handed_back",""" +
                """"requestId":"8164bbb2","text":"Queued with a broken photo"}}}""",
        )
        assertEquals(SessionEvent.QueuedMessageHandedBack("s1", "8164bbb2", "Queued with a broken photo"), handedBack)
        val after = event(
            """{"type":"notification","jsonrpc":"2.0","method":"daemon.session_notification","params":{"sessionId":"s1","notification":{"type":"queued_messages_discarded",""" +
                """"messages":[],"drainedRequestIds":[],"text":"Queued with a broken photo","requestId":"8164bbb2"}}}""",
        ) as SessionEvent.QueuedMessagesDiscarded
        assertEquals(emptyList<String>(), after.drained)
        assertEquals(emptyList<SessionEvent.DiscardedMessage>(), after.handedBack)
    }

    @Test
    fun terminalDataDecodesWithLiteralContent() {
        val events = framesOf("live-session")
            .filterIsInstance<Frame.Notification>()
            .mapNotNull { SessionEvent.fromNotification(it) }
        val data = events.filterIsInstance<SessionEvent.TerminalData>()

        assertTrue(data.isNotEmpty())
        assertTrue(data.any { "hi" in it.data })
        val exit = events.filterIsInstance<SessionEvent.TerminalExit>().single()
        assertEquals(data.first().terminalId, exit.terminalId)
        assertEquals(0, exit.exitCode)
    }

    @Test
    fun turnCompletionDecodesWithUsage() {
        val events = framesOf("live-session")
            .filterIsInstance<Frame.Notification>()
            .mapNotNull { SessionEvent.fromNotification(it) }
        val completed = events.filterIsInstance<SessionEvent.AgentTurnCompleted>()

        assertEquals(3, completed.size)
        assertEquals(listOf("completed", "completed", "cancelled"), completed.map { it.reason })
        assertNotNull(completed.first().tokenUsage)
        assertTrue(completed.first().tokenUsage!!.inputTokens > 0)
    }

    @Test
    fun unknownNotificationTypeDecodesToUnknown() {
        val frame = Frame.Notification(
            "daemon.session_notification",
            FrameCodec.json.parseToJsonElement(
                """{"sessionId":"s1","notification":{"type":"hook_execution_started","hookName":"lint"}}""",
            ).jsonObject,
        )

        val event = SessionEvent.fromNotification(frame)

        val expected = JsonObject(frame.params!!.getValue("notification").jsonObject + ("sessionId" to JsonPrimitive("s1")))
        assertEquals(SessionEvent.Unknown("s1", "hook_execution_started", expected), event)
    }

    @Test
    fun malformedKnownTypeDegradesToUnknownInsteadOfThrowing() {
        val frame = Frame.Notification(
            "daemon.session_notification",
            FrameCodec.json.parseToJsonElement(
                """{"sessionId":"s1","notification":{"type":"assistant_text_delta","messageId":42}}""",
            ).jsonObject,
        )

        val event = SessionEvent.fromNotification(frame) as SessionEvent.Unknown

        assertEquals("assistant_text_delta", event.type)
        assertEquals("s1", event.sessionId)
    }

    @Test
    fun malformedFramesThrowOnlySerializationException() {
        for (text in MALFORMED_FRAMES) {
            val thrown = try {
                FrameCodec.decode(text)
                null
            } catch (e: Exception) {
                e
            }
            assertTrue("decode(${text}) threw $thrown", thrown is SerializationException)
        }
    }

    @Test
    fun relayHandshakeFramesDecode() {
        val ok = allFrames().filterIsInstance<Frame.RelayAuthOk>().first()
        assertTrue(ok.clientId.isNotEmpty())

        val error = FrameCodec.decode("""{"type":"relay.auth_error","message":"bad token"}""")
        assertEquals(Frame.RelayAuthError("bad token"), error)
    }

    @Test
    fun archiveStateChangedIsASessionEvent() {
        val events = framesOf("live-session")
            .filterIsInstance<Frame.Notification>()
            .mapNotNull { SessionEvent.fromNotification(it) }
        val archive = events.filterIsInstance<SessionEvent.ArchiveStateChanged>().single()

        assertTrue(archive.sessionId.isNotEmpty())
        assertNotNull(archive.archivedAt)
    }

    @Test
    fun connectionStatusDecodes() {
        val status = allNotifications()
            .filter { it.method == SessionEvent.CONNECTION_STATUS }
            .map { FrameCodec.json.decodeFromJsonElement(ConnectionStatus.serializer(), it.params!!) }
            .first()

        assertTrue(status.isDroidCLIInPath)
        assertEquals("linux", status.platform)
    }

    @Test
    fun errorResponseDecodesToRpcError() {
        val response = framesOf("live-session")
            .filterIsInstance<Frame.Response>()
            .first { it.error != null }

        assertEquals(-32006, response.error!!.code)
        assertEquals("File changed since the edit started", response.error.message)
    }

    @Test
    fun authenticateRequestCarriesTheMetadataTheDaemonDemands() {
        val request = framesOf("live-session")
            .filterIsInstance<Frame.Request>()
            .first { it.method == "daemon.authenticate" }
        val params = FrameCodec.json.decodeFromJsonElement(AuthenticateParams.serializer(), request.params!!)

        assertEquals("<API_KEY>", params.apiKey)
        assertEquals("sdk", params.caller)
        assertEquals("sdk", params.metadata.tracing.app)
        assertEquals("ws_localhost", params.metadata.tracing.daemonTransport)
        assertEquals("0.9.1", params.metadata.sdk.version)
    }

    @Test
    fun encodedRequestMatchesTheWireEnvelope() {
        val encoded = FrameCodec.encode(
            Frame.Request(
                "id-1",
                "daemon.interrupt_session",
                FrameCodec.json.encodeToJsonElement(SessionIdParams.serializer(), SessionIdParams("s1")).jsonObject,
            ),
        )
        val obj = FrameCodec.json.parseToJsonElement(encoded).jsonObject

        assertEquals("2.0", obj.getValue("jsonrpc").jsonPrimitive.content)
        assertEquals("1.0.0", obj.getValue("factoryApiVersion").jsonPrimitive.content)
        assertEquals("1.201.1", obj.getValue("factoryProtocolVersion").jsonPrimitive.content)
        assertEquals("request", obj.getValue("type").jsonPrimitive.content)
        assertEquals("s1", obj.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content)
        assertEquals(Frame.Request("id-1", "daemon.interrupt_session", obj.getValue("params").jsonObject), FrameCodec.decode(encoded))
    }

    @Test
    fun aMessageWithAnImageAndTwoFilesEncodesAsTheRecordedProbe() {
        val recorded = framesOf("add-user-message-attachments").filterIsInstance<Frame.Request>().single().params!!
        fun data(field: String, index: Int) = recorded.getValue(field).jsonArray[index].jsonObject.getValue("data").jsonPrimitive.content
        val params = AddUserMessageParams(
            sessionId = recorded.getValue("sessionId").jsonPrimitive.content,
            text = "In one sentence each, name the colors in the image and quote the two files. Do not use tools.",
            images = listOf(ImageSource(data("images", 0))),
            files = listOf(FileSource.Pdf(data("files", 0), "probe.pdf"), FileSource.Text("hello from a text file", "notes.txt")),
        )
        assertEquals(recorded, FrameCodec.json.encodeToJsonElement(AddUserMessageParams.serializer(), params))
    }

    @Test
    fun serverRequestsSurfaceOnTheEventStream() {
        // Handled in DaemonConnectionTest; here assert the decode path keeps the request id.
        val request = allFrames()
            .filterIsInstance<Frame.Request>()
            .first { it.method == ServerMethods.ASK_USER }
        val decoded = FrameCodec.json.decodeFromJsonElement(
            AskUserRequest.serializer(),
            JsonObject(request.params.orEmpty() + ("requestId" to JsonPrimitive(request.id))),
        )

        assertEquals("Pick a color", decoded.questions.single().question)
        assertEquals(listOf("Red", "Blue"), decoded.questions.single().options)
        assertEquals(request.id, decoded.requestId)
    }

    @Test
    fun sessionNotificationCarriesSessionIdIntoEveryEvent() {
        val events = allNotifications()
            .filter { it.method == SessionEvent.SESSION_NOTIFICATION }
            .map { SessionEvent.fromNotification(it) }

        assertTrue(events.size > 100)
        assertTrue(events.all { it != null && it.sessionId.isNotEmpty() })
    }

    private val fixtures by lazy { loadFixtures() }

    private fun framesOf(name: String): List<Frame> = fixtures.getValue(name).map { it.frame }

    private fun allFrames(): List<Frame> = fixtures.values.flatten().map { it.frame }

    private fun allNotifications(): List<Frame.Notification> = allFrames().filterIsInstance<Frame.Notification>()
}
