// O nome do arquivo diz o que ele reúne (o apoio dos testes do webhook do terminal), não só a primeira declaração.
@file:Suppress("MatchingDeclarationName")

package com.zeny.hotel.payments

import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

/** O caminho do webhook do terminal do provedor [code]. */
fun terminalWebhookPath(code: Any) = "/api/v1/payments/webhooks/$code/terminal"

/** Um aviso do webhook do terminal com o [body] cru e o [token] (sem token, nenhum `Authorization`). */
fun MockMvc.terminalWebhook(
    code: Any,
    token: String?,
    body: String,
): MockHttpServletResponse =
    post(terminalWebhookPath(code)) {
        if (token != null) header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        contentType = MediaType.APPLICATION_JSON
        content = body
    }.andReturn().response

/** O corpo da notificação de order (`order.processed`), com o [orderId] em `data.id` e campos extras do provedor. */
fun terminalWebhookBody(orderId: String): String =
    """{"type":"order","action":"order.processed","api_version":"v1","live_mode":false,""" +
        """"data":{"id":"$orderId","status":"processed","external_reference":"ignorada"}}"""
