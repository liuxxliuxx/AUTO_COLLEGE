package com.upcpocket.app.upcauth

import com.upcpocket.app.account.RestrictedSchoolCredentialUse
import com.upcpocket.app.account.SchoolCredentialAccess
import com.upcpocket.app.account.SchoolCredentialUseResult
import com.upcpocket.app.account.api.SchoolAccountReference
import com.upcpocket.app.platform.diagnostics.DiagnosticModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** Only accepts the institution route emitted by the current official login page. */
class ZhihuishuInstitutionAuth(private val credentials: SchoolCredentialAccess) {
    sealed interface Result {
        class Callback(val url: String) : Result {
            override fun toString() = "Callback([REDACTED])"
        }
        data class Failure(val reason: UpcAuthFailure) : Result
    }

    @OptIn(RestrictedSchoolCredentialUse::class)
    suspend fun login(reference: SchoolAccountReference, entryUrl: String): Result =
        withContext(Dispatchers.IO) {
            val entry = entryUrl.toHttpUrlOrNull()
                ?: return@withContext Result.Failure(UpcAuthFailure.ACCESS_DENIED)
            val source = serviceFrom(entry) ?: return@withContext Result.Failure(UpcAuthFailure.ACCESS_DENIED)
            val policy = UpcCasService("cas.upc.edu.cn", source.toString(), source.host, source.encodedPath,
                source.queryParameterNames + "ticket")
            if (!policy.isCasLoginUrl(entry)) return@withContext Result.Failure(UpcAuthFailure.ACCESS_DENIED)
            val network = OkHttpUpcAuthTransport()
            val transport = object : UpcAuthTransport {
                override fun execute(request: UpcAuthHttpRequest): UpcAuthHttpResponse {
                    val response = network.execute(request)
                    val location = response.headers["location"]?.singleOrNull()?.toHttpUrlOrNull()
                        ?: return response
                    // A registered service may name HTTP. Never send its one-time ticket over HTTP.
                    val upgraded = secureCallback(source, location) ?: return response
                    return UpcAuthHttpResponse(response.status, response.headers + ("location" to listOf(upgraded.toString())),
                        response.body, response.transport)
                }
            }
            when (val result = credentials.withLoginCredential { credential ->
                if (credential.accountId != reference.accountId || credential.credentialGeneration != reference.credentialGeneration)
                    Result.Failure(UpcAuthFailure.ACCOUNT_CHANGED)
                else when (val cas = UpcCasLogin(policy, transport, module = DiagnosticModule.APP).login(credential, entryUrl)) {
                    is UpcCasLoginResult.Failure -> Result.Failure(cas.reason)
                    is UpcCasLoginResult.Callback -> secureCallback(source, cas.url)?.let { Result.Callback(it.toString()) }
                        ?: Result.Failure(UpcAuthFailure.ACCESS_DENIED)
                }
            }) {
                is SchoolCredentialUseResult.Success -> result.value
                is SchoolCredentialUseResult.Failure -> Result.Failure(UpcAuthFailure.ACCOUNT_UNAVAILABLE)
            }
        }

    companion object {
        /** Resolve the registered state and service from the same public school picker as the platform. */
        suspend fun officialEntry(): String? = withContext(Dispatchers.IO) {
            val directory = "https://user.zhihuishu.com/zhsuser/accountV2/findSchoolV2?page=1&pageSize=9999"
            val response = try {
                OkHttpUpcAuthTransport(maxBytes = 3L * 1024 * 1024).execute(UpcAuthHttpRequest("GET",directory))
            } catch (_: UpcAuthTransportException) { return@withContext null }
            if(response.status != 200) return@withContext null
            val body = runCatching { JSONObject(response.text()) }.getOrNull() ?: return@withContext null
            val rows = body.optJSONArray("rt") ?: return@withContext null
            if(body.optInt("status") != 200) return@withContext null
            val school = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .singleOrNull { it.optString("name") == "中国石油大学（华东）" } ?: return@withContext null
            val registered = school.optString("loginUrl").toHttpUrlOrNull() ?: return@withContext null
            val validation = "https://cas.upc.edu.cn/cas/login".toHttpUrl().newBuilder()
                .addQueryParameter("service",registered.toString()).build()
            if (serviceFrom(validation) == null) return@withContext null
            val secure = registered.newBuilder().scheme("https").port(443).build()
            val handoff = try {
                OkHttpUpcAuthTransport().execute(UpcAuthHttpRequest("GET",secure.toString()))
            } catch (_: UpcAuthTransportException) { return@withContext null }
            val location = handoff.header("location")?.toHttpUrlOrNull() ?: return@withContext null
            if (handoff.status !in 300..399 || !location.isEndpoint("cas.upc.edu.cn","/cas/login")) return@withContext null
            val entry = location.newBuilder().scheme("https").port(443).build()
            val target = serviceFrom(entry) ?: return@withContext null
            if (target.queryParameterNames.any { target.queryParameterValues(it) != registered.queryParameterValues(it) })
                return@withContext null
            entry.toString()
        }

        fun isInstitutionEntry(raw: String): Boolean = raw.toHttpUrlOrNull()?.let(::serviceFrom) != null

        private fun serviceFrom(entry: HttpUrl): HttpUrl? {
            if (!entry.isHttps || !entry.isEndpoint("cas.upc.edu.cn", "/cas/login")) return null
            val target = entry.queryParameterValues("service").singleOrNull()?.toHttpUrlOrNull() ?: return null
            if (!target.isEndpoint("upcsso.zhihuishu.com", "/authorize")) return null
            val required = setOf("portal", "response_type", "scope", "client_id", "redirect_uri", "state")
            if (target.queryParameterNames != required || required.any { target.queryParameterValues(it).size != 1 }) return null
            val callback = target.queryParameter("redirect_uri")?.toHttpUrlOrNull() ?: return null
            if (!callback.isEndpoint("oc.zhihuishu.com", "/oauth/callback/upc") || callback.query != null) return null
            if (target.queryParameter("portal") != "14" || target.queryParameter("scope") != "read" ||
                target.queryParameter("response_type") != "code" || target.queryParameter("state").isNullOrBlank() ||
                target.queryParameter("client_id") != "zhihuishuupc") return null
            return target
        }

        private fun HttpUrl.isEndpoint(expectedHost: String, path: String) =
            host == expectedHost && encodedPath == path && username.isEmpty() && password.isEmpty() &&
                port == HttpUrl.defaultPort(scheme) && fragment == null

        private fun secureCallback(source: HttpUrl, target: HttpUrl): HttpUrl? {
            if (!target.isEndpoint(source.host, source.encodedPath) ||
                target.queryParameterNames != source.queryParameterNames + "ticket" ||
                source.queryParameterNames.any { target.queryParameterValues(it) != source.queryParameterValues(it) } ||
                target.queryParameterValues("ticket").singleOrNull()?.startsWith("ST-") != true) return null
            return target.newBuilder().scheme("https").port(443).build()
        }
    }
}
