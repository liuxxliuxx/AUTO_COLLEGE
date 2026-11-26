package com.upcpocket.app.upcauth

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZhihuishuInstitutionAuthTest {
    private val service = "https://upcsso.zhihuishu.com/authorize".toHttpUrl().newBuilder()
        .addQueryParameter("portal", "14").addQueryParameter("response_type","code")
        .addQueryParameter("scope","read").addQueryParameter("client_id","zhihuishuupc")
        .addQueryParameter("redirect_uri","https://oc.zhihuishu.com/oauth/callback/upc")
        .addQueryParameter("state","session-scoped-example").build()

    private fun entry(serviceUrl: String) = "https://cas.upc.edu.cn/cas/login".toHttpUrl().newBuilder()
        .addQueryParameter("service", serviceUrl).build().toString()

    @Test fun acceptsOnlyUpcInstitutionWithExpectedCallback() {
        assertTrue(ZhihuishuInstitutionAuth.isInstitutionEntry(entry(service.toString())))
        assertFalse(ZhihuishuInstitutionAuth.isInstitutionEntry(entry(service.newBuilder()
            .setQueryParameter("redirect_uri","https://example.org/oauth/callback/upc").build().toString())))
        assertFalse(ZhihuishuInstitutionAuth.isInstitutionEntry(entry(service.newBuilder()
            .setQueryParameter("client_id","another-client").build().toString())))
        assertFalse(ZhihuishuInstitutionAuth.isInstitutionEntry(entry(service.newBuilder()
            .addQueryParameter("redirect_uri","https://example.org").build().toString())))
        assertFalse(ZhihuishuInstitutionAuth.isInstitutionEntry(entry(service.toString()).replace("cas.upc.edu.cn","example.org")))
    }
}
