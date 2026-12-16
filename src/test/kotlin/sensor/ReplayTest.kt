package sensor

import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.util.UUID
import java.util.concurrent.CompletableFuture

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["mqtt.port=\${MQTT_PORT:1883}"])
class ReplayTest @Autowired constructor(
    private val http: TestRestTemplate,
    @param:Value("\${mqtt.port}") private val port: Int
) {
    private val device = UUID.randomUUID().toString()
    private val path = "/devices/$device"
    private val now = System.currentTimeMillis() - 1000

    private fun event(seq: Int, at: Long = now, boot: String = "one", value: Int = 21350) =
        """{"boot":"$boot","seq":$seq,"measuredMs":$at,"milliC":$value}"""

    private fun submit(body: String): Int {
        val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON }
        return http.postForEntity("$path/readings", HttpEntity(body, headers), String::class.java)
            .statusCode.value()
    }

    private fun status(query: String = ""): JsonNode {
        val response = http.getForEntity("$path/status$query", JsonNode::class.java)
        assertThat(response.statusCode.value()).isEqualTo(200)
        return response.body!!
    }

    @Test
    fun lateReadingClosesGapWithoutRewritingHistory() {
        assertThat(submit(event(1, now - 2000))).isEqualTo(204)
        assertThat(submit(event(3))).isEqualTo(204)
        val before = status()
        assertThat(before.at("/gaps/0/first").intValue()).isEqualTo(2)
        assertThat(before.at("/gaps/0/last").intValue()).isEqualTo(2)
        assertThat(submit(event(2, now - 1000))).isEqualTo(204)
        assertThat(submit(event(2, now - 1000))).isEqualTo(204)
        val after = status()
        assertThat(after["gaps"].size()).isZero()
        assertThat(after["count"].intValue()).isEqualTo(3)
        assertThat(after.at("/latest/seq").intValue()).isEqualTo(3)
        assertThat(status("?through=" + before["through"])).isEqualTo(before)
    }

    @Test
    fun restartKeepsSequenceRangesSeparate() {
        assertThat(submit(event(Int.MAX_VALUE, now - 1))).isEqualTo(204)
        assertThat(submit(event(1, boot = "two"))).isEqualTo(204)
        val state = status()
        assertThat(state.at("/latest/boot").asText()).isEqualTo("two")
        assertThat(state["gaps"].size()).isEqualTo(1)
        assertThat(state.at("/gaps/0/boot").asText()).isEqualTo("one")
        assertThat(state.at("/gaps/0/first").intValue()).isEqualTo(1)
        assertThat(state.at("/gaps/0/last").intValue()).isEqualTo(Int.MAX_VALUE - 1)
    }

    @Test
    fun unknownReplayCursorDoesNotFollowFutureReadings() {
        assertThat(submit(event(1))).isEqualTo(204)
        val response = http.getForEntity("$path/status?through=${Long.MAX_VALUE}", String::class.java)
        assertThat(response.statusCode.value()).isEqualTo(404)
    }

    @Test
    fun newDeliveryOfOldDataIsStale() {
        assertThat(submit(event(1, now - 600000))).isEqualTo(204)
        assertThat(status()["stale"].booleanValue()).isTrue()
    }

    @Test
    fun conflictingWritersCannotBothWin() {
        val jobs = listOf(20000, 22000).map { value ->
            CompletableFuture.supplyAsync { submit(event(1, value = value)) }
        }
        val codes = jobs.map { it.join() }
        assertThat(codes).containsExactlyInAnyOrder(204, 409)
        assertThat(status().at("/latest/milliC").intValue())
            .isEqualTo(if (codes.first() == 204) 20000 else 22000)
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", "null", "0", "future", "float", "extra", "duplicate", "overflow"])
    fun rejectsInvalidPayloads(input: String) {
        val body = when (input) {
            "0" -> event(0)
            "future" -> event(1, Long.MAX_VALUE)
            "float" -> event(1).replace("21350", "21.35")
            "extra" -> event(1).replace("{", """{"unit":"F",""")
            "duplicate" -> event(1).replace("{", """{"seq":2,""")
            "overflow" -> event(1).replace("21350", "9223372036854775808")
            else -> input
        }
        assertThat(submit(body)).isEqualTo(400)
        assertThat(http.getForEntity("$path/status", String::class.java).statusCode.value()).isEqualTo(404)
    }

    @Test
    fun mqttReconnectAndHttpReplayShareOneHistory() {
        val client = MqttClient("tcp://127.0.0.1:$port", MqttClient.generateClientId(), MemoryPersistence())
        try {
            for (batch in listOf(listOf(event(1)), listOf("invalid", event(1), event(1, value = 0), event(2)))) {
                client.connect()
                for (body in batch) client.publish("beds/$device/temperature", body.toByteArray(), 1, false)
                client.disconnect()
            }
            await().untilAsserted { assertThat(status()["count"].intValue()).isEqualTo(2) }
            assertThat(submit(event(1))).isEqualTo(204)
            assertThat(submit(event(2, value = 0))).isEqualTo(409)
            assertThat(status().at("/latest/seq").intValue()).isEqualTo(2)
        } finally {
            client.close()
        }
    }
}
