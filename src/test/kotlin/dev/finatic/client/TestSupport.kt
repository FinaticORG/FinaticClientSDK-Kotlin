package dev.finatic.client

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer

fun envelope(data: String, meta: String = "null") =
    """{"success":{"data":$data,"meta":$meta},"error":null,"trace_id":"t"}"""

fun json(body: String, code: Int = 200) =
    MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

fun MockWebServer.baseUrl(): String = url("/").toString().trimEnd('/')

const val ACCT = "8b0a7c1e-1111-4222-8333-444455556666"
