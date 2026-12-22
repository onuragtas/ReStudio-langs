package dev.restudio.data.ai.agent

import com.google.gson.JsonObject
import java.util.Locale

/**
 * The usage of one model call, as the service reports it. [input] contains the cache reads [cachedInput] and the cache
 * writes [cacheWrite]. [cost] is the amount that the service charged, in US dollars: OpenRouter and NanoGPT give it in
 * `usage.cost`. [estimatedCost] is the estimate of the service, for example `usage.estimated_cost` of NanoGPT.
 */
data class AgentCallUsage(
  val input: Int = 0,
  val output: Int = 0,
  val cachedInput: Int = 0,
  val reasoning: Int = 0,
  val cost: Double? = null,
  val estimatedCost: Double? = null,
  val cacheWrite: Int = 0,
) {
  companion object {
    /** Reads the `usage` object of the OpenAI chat completions API and the cost fields of OpenRouter and NanoGPT. */
    fun openAi(usage: JsonObject): AgentCallUsage = AgentCallUsage(
      input = usage.int("prompt_tokens") ?: 0,
      output = usage.int("completion_tokens") ?: 0,
      cachedInput = usage.obj("prompt_tokens_details")?.int("cached_tokens") ?: usage.int("cached_tokens") ?: 0,
      reasoning = usage.obj("completion_tokens_details")?.int("reasoning_tokens") ?: 0,
      cost = usage.double("cost"),
      estimatedCost = usage.double("estimated_cost"),
      cacheWrite = usage.obj("prompt_tokens_details")?.int("cache_write_tokens") ?: 0,
    )

    /** Reads the `usage` object of the Anthropic messages API. The input tokens there do not contain the cache. */
    fun anthropic(usage: JsonObject, previous: AgentCallUsage?): AgentCallUsage {
      val cached = usage.int("cache_read_input_tokens") ?: previous?.cachedInput ?: 0
      val written = usage.int("cache_creation_input_tokens") ?: previous?.cacheWrite ?: 0
      val input = usage.int("input_tokens")?.let { it + cached + written } ?: previous?.input ?: 0
      return AgentCallUsage(input, usage.int("output_tokens") ?: previous?.output ?: 0, cached, cacheWrite = written)
    }

    private fun JsonObject.obj(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.int(name: String): Int? = get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }
    private fun JsonObject.double(name: String): Double? =
      get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() && it >= 0 }
  }
}

/**
 * The prices of a model in US dollars for one million tokens, as opencode keeps them: input, output, cache read
 * ([cachedInput]) and cache write. A zero price is not set.
 */
data class AgentPrices(val input: Double = 0.0, val output: Double = 0.0, val cachedInput: Double = 0.0, val cacheWrite: Double = 0.0) {
  val isSet: Boolean get() = input > 0 || output > 0

  /** The cost of [usage]. A cache read or a cache write without its own price costs the input price. */
  fun cost(usage: AgentCallUsage): Double {
    val cached = usage.cachedInput.coerceIn(0, usage.input)
    val written = usage.cacheWrite.coerceIn(0, usage.input - cached)
    val plain = usage.input - cached - written
    return (plain * input + cached * (cachedInput.takeIf { it > 0 } ?: input) + written * (cacheWrite.takeIf { it > 0 } ?: input) +
            usage.output * output) / 1_000_000
  }

  companion object {
    /** Reads a price that the user typed. A comma is a decimal point too. An empty or a wrong text is no price. */
    fun parse(text: String): Double = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: 0.0
  }
}

/**
 * The usage of a chat: the model calls, the tokens and the cost. The cost of a call comes from the [AgentPrices] of
 * the settings when the user typed them, else from the cost of the service, else from the estimate of the service.
 * [serviceCost] adds the costs that the service gave, for a comparison. [unpriced] counts the calls without a cost.
 */
data class AgentUsageTotals(
  val requests: Int = 0,
  val input: Long = 0,
  val output: Long = 0,
  val cachedInput: Long = 0,
  val reasoning: Long = 0,
  val cost: Double = 0.0,
  val unpriced: Int = 0,
  val cacheWrite: Long = 0,
  val serviceCost: Double = 0.0,
) {
  val hasCost: Boolean get() = requests > unpriced

  fun plus(usage: AgentCallUsage, prices: AgentPrices): AgentUsageTotals {
    val price = prices.takeIf { it.isSet }?.cost(usage) ?: usage.cost ?: usage.estimatedCost
    return AgentUsageTotals(requests + 1, input + usage.input, output + usage.output, cachedInput + usage.cachedInput, reasoning + usage.reasoning,
                            cost + (price ?: 0.0), unpriced + if (price == null) 1 else 0, cacheWrite + usage.cacheWrite,
                            serviceCost + (usage.cost ?: 0.0))
  }

  /** The sum of this usage and [other], for example of two days. */
  fun add(other: AgentUsageTotals) = AgentUsageTotals(requests + other.requests, input + other.input, output + other.output,
                                                      cachedInput + other.cachedInput, reasoning + other.reasoning, cost + other.cost,
                                                      unpriced + other.unpriced, cacheWrite + other.cacheWrite, serviceCost + other.serviceCost)

  /** The usage from [start] to this one, for example the usage of one task. */
  fun minus(start: AgentUsageTotals) = AgentUsageTotals(requests - start.requests, input - start.input, output - start.output,
                                                        cachedInput - start.cachedInput, reasoning - start.reasoning, cost - start.cost,
                                                        unpriced - start.unpriced, cacheWrite - start.cacheWrite, serviceCost - start.serviceCost)

  fun toJson() = JsonObject().apply {
    addProperty("requests", requests)
    addProperty("input", input)
    addProperty("output", output)
    addProperty("cachedInput", cachedInput)
    addProperty("reasoning", reasoning)
    addProperty("cost", cost)
    addProperty("unpriced", unpriced)
    addProperty("cacheWrite", cacheWrite)
    addProperty("serviceCost", serviceCost)
  }

  companion object {
    fun fromJson(json: JsonObject?): AgentUsageTotals {
      if (json == null) return AgentUsageTotals()
      fun long(name: String) = json.get(name)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0
      fun double(name: String) = json.get(name)?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
      return AgentUsageTotals(long("requests").toInt(), long("input"), long("output"), long("cachedInput"), long("reasoning"),
                              double("cost"), long("unpriced").toInt(), long("cacheWrite"), double("serviceCost"))
    }

    /** A token count in short form: 950, 12.4k, 1.2M. */
    fun tokens(count: Long): String = when {
      count >= 1_000_000 -> String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0)
      count >= 1_000 -> String.format(Locale.ROOT, "%.1fk", count / 1_000.0)
      else -> count.toString()
    }

    /** An amount in US dollars. A small amount keeps four decimals, so the cost of one call shows. */
    fun money(amount: Double): String = when {
      amount >= 1 -> String.format(Locale.ROOT, "$%.2f", amount)
      else -> String.format(Locale.ROOT, "$%.4f", amount)
    }
  }
}
