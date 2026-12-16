package sensor

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
@ConditionalOnProperty("mqtt.port")
class Mqtt(
    @Value("\${mqtt.port}") port: Int,
    private val json: ObjectMapper,
    private val readings: Readings
) : MqttCallbackExtended {
    private val log = LoggerFactory.getLogger(javaClass)
    private val client = MqttClient("tcp://127.0.0.1:$port", MqttClient.generateClientId(), MemoryPersistence())
    private val topic = "beds/+/temperature"

    @PostConstruct
    fun start() {
        client.setCallback(this)
        client.connect(MqttConnectOptions().apply { isAutomaticReconnect = true })
        client.subscribe(topic, 1)
    }

    override fun connectComplete(reconnect: Boolean, uri: String) {
        if (reconnect) client.subscribe(topic, 1)
        log.info("MQTT connected")
    }

    override fun messageArrived(topic: String, message: MqttMessage) {
        try {
            readings.accept(topic.split('/')[1], json.readTree(message.payload))
        } catch (e: JsonProcessingException) {
            log.warn("Skipped invalid MQTT JSON")
        } catch (e: ResponseStatusException) {
            log.warn("Skipped MQTT reading: {}", e.statusCode)
        }
    }

    override fun connectionLost(cause: Throwable?) = log.warn("MQTT disconnected")
    override fun deliveryComplete(token: IMqttDeliveryToken) = Unit

    @PreDestroy
    fun stop() {
        if (client.isConnected) client.disconnect()
        client.close()
    }
}
