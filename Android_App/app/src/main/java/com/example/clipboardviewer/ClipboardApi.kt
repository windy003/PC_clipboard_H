package com.example.clipboardviewer

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 一条收藏。id 为云端主键，用于删除。 */
data class FavItem(val id: Int, val text: String, val description: String)

/** 一个收藏夹及其条目。 */
data class Folder(val name: String, val items: List<FavItem>)

/** Worker 返回的业务错误（带 HTTP 状态码，401 表示未登录/过期）。 */
class ApiException(message: String, val code: Int = 0) : Exception(message)

/**
 * 访问 Cloudflare Worker 的最小客户端：登录、读取全部收藏夹、整包保存、按 id 删除。
 * 只用 JDK 自带的 HttpURLConnection + org.json，无第三方网络/JSON 依赖。
 *
 * 这些方法会阻塞网络，请在后台线程（Dispatchers.IO）调用。
 */
object ClipboardApi {
    // 带浏览器 UA：Cloudflare 边缘会拦截脚本默认 UA（错误码 1010）。
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /** 去掉末尾斜杠；没写协议时默认补 https://。 */
    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty() ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return "https://$trimmed"
    }

    private fun post(baseUrl: String, path: String, payload: JSONObject, token: String?): JSONObject {
        val conn: HttpURLConnection = try {
            URL(normalizeUrl(baseUrl) + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiException("Worker 地址无效：${e.message ?: baseUrl}")
        }
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", UA)
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")

            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                if (text.trimStart().startsWith("{")) JSONObject(text) else JSONObject()
            } catch (e: Exception) {
                JSONObject()
            }
            if (code !in 200..299) {
                throw ApiException(json.optString("error", "HTTP $code"), code)
            }
            if (!json.optBoolean("ok", true)) {
                throw ApiException(json.optString("error", "请求失败"), code)
            }
            return json
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException("网络错误：${e.message ?: "连接失败"}")
        } catch (e: Exception) {
            throw ApiException("请求失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    /** 登录，返回 (token, 过期时间秒)。失败抛 ApiException。 */
    fun login(workerUrl: String, username: String, password: String): Pair<String, Long> {
        val payload = JSONObject().put("username", username).put("password", password)
        val json = post(workerUrl, "/login", payload, null)
        val token = json.optString("token")
        if (token.isEmpty()) throw ApiException("登录响应缺少 token")
        return token to json.optLong("expires_at", 0L)
    }

    /** 拉取当前账号的全部收藏夹（保持云端顺序）。失败抛 ApiException。 */
    fun loadAll(workerUrl: String, token: String): List<Folder> {
        val json = post(workerUrl, "/load", JSONObject(), token)
        val favs = json.optJSONObject("favorites") ?: return emptyList()
        val folders = mutableListOf<Folder>()
        for (name in favs.keys()) {
            val arr = favs.optJSONArray(name) ?: continue
            val items = mutableListOf<FavItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o != null) {
                    items.add(
                        FavItem(
                            id = o.optInt("id", 0),
                            text = o.optString("text", ""),
                            description = o.optString("description", "")
                        )
                    )
                } else {
                    val raw = arr.optString(i, "")
                    if (raw.isNotEmpty()) items.add(FavItem(0, raw, ""))
                }
            }
            folders.add(Folder(name, items))
        }
        return folders
    }

    /** 用给定的收藏夹列表全量替换云端数据（顺序即列表顺序）。失败抛 ApiException。 */
    fun saveAll(workerUrl: String, token: String, folders: List<Folder>) {
        val favorites = JSONObject()
        for (folder in folders) {
            val arr = JSONArray()
            for (item in folder.items) {
                arr.put(
                    JSONObject()
                        .put("text", item.text)
                        .put("description", item.description)
                )
            }
            favorites.put(folder.name, arr)
        }
        post(workerUrl, "/save", JSONObject().put("favorites", favorites), token)
    }

    /** 按条目 id 删除一条收藏。失败抛 ApiException。 */
    fun deleteItem(workerUrl: String, token: String, id: Int) {
        post(workerUrl, "/delete", JSONObject().put("id", id), token)
    }
}
