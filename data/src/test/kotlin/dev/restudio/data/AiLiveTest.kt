package dev.restudio.data

import dev.restudio.data.ai.AiClient
import dev.restudio.data.ai.AiCompletionClient
import dev.restudio.data.ai.AiCompletionContext
import dev.restudio.data.ai.AiCompletionText
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiInlineEdit
import dev.restudio.data.ai.AiProvider
import junit.framework.TestCase
import java.util.concurrent.TimeUnit

/**
 * "Edit Code with AI" and the code completion with a real model on a llama.cpp server. It runs only with
 * `-Prestudio.agent.llm=<base URL>`. The test checks the result loosely, because a model can choose other words.
 */
class AiLiveTest : TestCase() {
  private val baseUrl = System.getProperty("restudio.agent.llm").orEmpty()
  private val model = System.getProperty("restudio.agent.model").orEmpty().ifEmpty { "local" }

  fun `test a real model edits the selected code`() {
    if (baseUrl.isEmpty()) return
    val text = "fun price(amount: Int): Int {\n  return amount * 2\n}\n\nfun main() = println(price(3))\n"
    val start = text.indexOf("fun price")
    val end = text.indexOf("\n\nfun main") + 1
    val context = AiInlineEdit.context("Price.kt", "Kotlin", text, start, end)
    val client = AiClient(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, baseUrl, model, null, 4_096))
    val answer = client.complete(AiInlineEdit.request(context, "Multiply by 3, not by 2."))
    val code = AiInlineEdit.result(answer, context.code)
    println("answer:\n$answer\n---\ncode:\n$code")
    assertTrue(code, code.contains("fun price") && code.contains("* 3"))
    assertFalse(code, code.contains("fun main"))
    assertFalse(code, code.contains("```"))
    assertTrue(code.endsWith("\n"))
  }

  fun `test a real model completes the code at the caret`() {
    if (baseUrl.isEmpty()) return
    val prefix = "fun isEven(number: Int): Boolean {\n  return "
    val suffix = "\n}\n"
    val client = AiCompletionClient(baseUrl, model, null)
    val raw = client.complete(AiCompletionContext(prefix, suffix)).get(5, TimeUnit.MINUTES)
    val text = AiCompletionText.clean(raw, suffix, prefix)
    println("raw:\n$raw\n---\ntext:\n$text")
    assertTrue(text, text.contains("%") || text.contains("and") || text.contains("rem"))
    assertFalse(text, text.startsWith(" ") || text.contains("}"))
  }
}
