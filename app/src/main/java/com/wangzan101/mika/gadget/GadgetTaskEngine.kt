package com.wangzan101.mika.gadget

import android.content.Context
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.TaskEngine
import com.darlisonfarich.gadgetlink.commands.TaskEngineException
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.remote.RemoteStatus
import com.wangzan101.mika.core.remote.RemoteTaskError
import com.wangzan101.mika.core.remote.RemoteTaskService
import com.wangzan101.mika.settings.configFor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Grupo C no app: phone.run_task e família sobre o motor Mika real
 * ([RemoteTaskService] + RemoteTaskHub, o mesmo caminho do MCP/HTTP), com
 * escopo próprio "gadgetlink" — tarefa do link só é vista/alterada pelo link.
 *
 * Modelo principal não configurado = erro honesto model_not_configured antes
 * de criar tarefa nenhuma (nunca task_id fingido). Pagamento/confirmação/
 * takeover ficam waiting_on_phone no motor: answer/steer neles devolvem
 * needs_phone — o link nunca aprova pagamento nem confirmação.
 */
internal class GadgetTaskEngine(context: Context) : TaskEngine {
    private val app = context.applicationContext as MikaApp
    private val service get() = RemoteTaskService(app.remoteTasks.scope(OWNER))

    override fun runTask(goal: String, requestId: String?, conversation: String?): JsonObject {
        if (app.providers.configFor(ModelRole.Main) == null)
            throw TaskEngineException(ErrorCode.UNAVAILABLE, "model_not_configured")
        return mapped { RemoteStatus.describe(service.start(goal, conversation, requestId)) }
    }

    override fun listTasks(limit: Int): JsonObject = mapped {
        buildJsonObject {
            putJsonArray("tasks") { service.list(limit).forEach { add(RemoteStatus.describe(it)) } }
        }
    }

    override fun taskStatus(taskId: String): JsonObject =
        mapped { RemoteStatus.describe(service.get(taskId)) }

    override fun waitTask(taskId: String, timeoutS: Int): JsonObject = mapped {
        val r = runBlocking { service.wait(taskId, timeoutS) }
        buildJsonObject {
            RemoteStatus.describe(r.task).forEach { (k, v) -> put(k, v) }
            put("changed", r.changed)
        }
    }

    override fun steerTask(taskId: String, text: String): JsonObject = mapped {
        val r = service.steer(taskId, text)
        buildJsonObject { put("task_id", r.taskId); put("message_id", r.messageId); put("accepted", true) }
    }

    override fun answerTask(taskId: String, text: String): JsonObject = mapped {
        buildJsonObject { put("task_id", service.answer(taskId, text)); put("accepted", true) }
    }

    override fun cancelTask(taskId: String): JsonObject = mapped {
        val r = service.cancel(taskId)
        buildJsonObject {
            put("task_id", r.taskId); put("accepted", r.accepted)
            r.status?.let { put("status", it) }
        }
    }

    /** Erro do motor vira código fixo curto — sem goal/texto/credencial no detail. */
    private fun <T> mapped(block: () -> T): T = try {
        block()
    } catch (e: RemoteTaskError.NeedsPhone) {
        throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "needs_phone")
    } catch (e: RemoteTaskError.QuestionClosed) {
        throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "question_closed")
    } catch (e: RemoteTaskError) {
        val (code, detail) = when (e.code) {
            RemoteTaskError.Code.NOT_FOUND -> ErrorCode.EXECUTOR_ERROR to "not_found"
            RemoteTaskError.Code.INVALID_ARGUMENT -> ErrorCode.EXECUTOR_ERROR to "invalid_argument"
            RemoteTaskError.Code.CONFLICT -> ErrorCode.EXECUTOR_ERROR to "conflict"
            RemoteTaskError.Code.GONE -> ErrorCode.EXECUTOR_ERROR to "gone"
            RemoteTaskError.Code.UNAVAILABLE -> ErrorCode.UNAVAILABLE to "task_unavailable"
        }
        throw TaskEngineException(code, detail)
    }

    companion object { const val OWNER = "gadgetlink" }
}
