package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

class Api(
    private val store: Store,
    private val device: () -> JSONObject,
    private val installed: (String) -> Boolean = { false },
    private val requestSync: () -> Unit = {},
    private val refreshWork: (force: Boolean, from: LocalDate?) -> Unit = { _, _ -> },
    private val runEvening: () -> Unit = { store.settleEvening() },
) {
    class Response(val status: Int, val body: Any)

    fun handle(method: String, url: String, body: String?): Response {
        return try {
            val input = if (body.isNullOrBlank()) JSONObject() else parseObject(body)
            val path = url.substringBefore('?')
            if (method == "GET" || method == "DELETE" || path == "/api/evening" || path == "/api/retry" ||
                (method == "POST" && path == "/api/payments/reset")) {
                if (input.length() != 0) throw InputError("요청 형식을 확인해 주세요.")
            }
            val result = dispatch(method, path, url.substringAfter('?', ""), input)
            if (method != "GET") requestSync()
            Response(200, result)
        } catch (_: MissingItem) {
            error(404, "요청한 항목을 찾을 수 없어요.")
        } catch (e: InputError) {
            error(400, e.message ?: "입력한 내용을 확인해 주세요.")
        } catch (_: Exception) {
            // JSON 예외와 기기 콜백의 메시지는 입력값을 포함할 수 있다.
            error(400, "요청을 처리하지 못했어요. 입력한 내용을 확인해 주세요.")
        }
    }

    private fun error(status: Int, message: String) = Response(status, JSONObject().put("error", message))
    private fun status() = store.status(device())

    private fun sources() = JSONObject().put("items", JSONArray(Store.SOURCES.map { (pkg, name) ->
        JSONObject().put("package", pkg).put("label", name).put("installed", installed(pkg))
            .put("enabled", store.isSourceEnabled(pkg))
    }))

    private fun JSONObject.required(key: String) = str(key)?.takeIf { it.isNotBlank() }
        ?: throw InputError("입력한 내용을 확인해 주세요.")

    private fun dispatch(method: String, path: String, query: String, data: JSONObject): JSONObject {
        val route = "$method $path"
        return when (route) {
            "GET /api/status" -> status()
            "GET /api/cards" -> store.cards()
            "POST /api/cards" -> {
                store.saveCard(data)
                store.cards()
            }
            "POST /api/cards/unknown/forget" -> {
                val last4 = if (data.isNull("last4")) null else data.str("last4")?.ifBlank { null }
                if ((!data.isNull("last4") && data.opt("last4") !is String) ||
                    (last4 != null && !last4.matches(Regex("[0-9]{4}")))) {
                    throw InputError("카드 끝자리를 확인해 주세요.")
                }
                store.forgetUnknown(data.required("issuer"), last4)
                store.cards()
            }
            "GET /api/payments" -> {
                val raw = query.split('&').firstOrNull { it.substringBefore('=') == "days" }
                val days = if (raw == null) 45 else raw.substringAfter('=', "").toIntOrNull()
                    ?: throw InputError("조회할 일수를 숫자로 입력해 주세요.")
                store.payments(days)
            }
            "POST /api/payments/reset" -> store.resetChoices()
            "POST /api/payments/undo" -> {
                if (data.keys().asSequence().any { it != "id" && it != "forget" }) {
                    throw InputError("요청 형식을 확인해 주세요.")
                }
                val id = when (val value = data.opt("id")) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> null
                }?.takeIf { it > 0 } ?: throw InputError("결제 번호를 확인해 주세요.")
                if (data.has("forget") && data.opt("forget") !is Boolean) {
                    throw InputError("가게를 잊을지 골라 주세요.")
                }
                store.undoChoice(id, data.optBoolean("forget"))
            }
            "GET /api/rules" -> {
                refreshWork(false, null)
                store.rules()
            }
            "PUT /api/rules" -> {
                if (!data.has("solo") && !data.has("grocery")) throw InputError("바꿀 가게 목록을 입력해 주세요.")
                store.updateRules(data)
                store.rules()
            }
            "POST /api/memory/forget" -> {
                store.forgetMemory(data.required("key"))
                store.rules()
            }
            "POST /api/evening" -> {
                runEvening()
                status()
            }
            "PUT /api/start" -> {
                store.setStartDate(data.str("start_date"))
                status()
            }
            "PUT /api/connection" -> {
                store.setConnection(data.required("code"))
                status()
            }
            "DELETE /api/connection" -> {
                store.setConnection(null)
                status()
            }
            "POST /api/retry" -> {
                store.retry()
                status()
            }
            "GET /api/sources" -> sources()
            "PUT /api/sources" -> {
                val enabled = data.opt("enabled") as? Boolean ?: throw InputError("알림을 읽을지 골라 주세요.")
                store.setSource(data.required("package"), enabled)
                sources()
            }
            "GET /api/import" -> store.importPreview()
            "POST /api/import" -> store.confirmImport(data, refreshWork)
            "DELETE /api/import" -> {
                store.cancelImport()
                store.importPreview()
            }
            else -> {
                val id = path.substringAfterLast('/').toLongOrNull()?.takeIf { it > 0 } ?: throw MissingItem()
                when (route.substringBeforeLast('/')) {
                    "PUT /api/cards" -> {
                        store.saveCard(data, id)
                        store.cards()
                    }
                    "DELETE /api/cards" -> {
                        store.deleteCard(id)
                        store.cards()
                    }
                    "PUT /api/payments" -> {
                        if (data.has("remember") && data.opt("remember") !is Boolean) {
                            throw InputError("가게를 기억할지 골라 주세요.")
                        }
                        store.updatePayment(id, data.required("share"), data.optBoolean("remember"))
                    }
                    else -> throw MissingItem()
                }
            }
        }
    }
}
