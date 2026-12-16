package sensor

import com.fasterxml.jackson.databind.JsonNode
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@SpringBootApplication(proxyBeanMethods = false)
class Sensor

fun main(args: Array<String>) {
    runApplication<Sensor>(*args)
}

private val identifier = Regex("[A-Za-z0-9_-]{1,48}")

private fun valid(condition: Boolean) {
    if (!condition) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid reading or device")
}

private fun JsonNode.number(name: String): Long {
    val field = path(name)
    valid(field.isIntegralNumber && field.canConvertToLong())
    return field.longValue()
}

@Service
class Readings(private val db: JdbcClient, private val transaction: TransactionTemplate) {
    fun accept(device: String, data: JsonNode) {
        valid(device.matches(identifier) && data.isObject && data.size() == 4)
        val boot = data.path("boot").textValue()
        valid(boot != null && boot.matches(identifier))
        val seq = data.number("seq")
        val measured = data.number("measuredMs")
        val temperature = data.number("milliC")
        valid(seq in 1..Int.MAX_VALUE && measured in 1..System.currentTimeMillis())
        valid(temperature in -50000..100000)

        transaction.executeWithoutResult {
            // Allocate IDs in commit order for this device so a replay cursor stays stable.
            db.sql("select pg_advisory_xact_lock(hashtext(?))").param(device)
                .query { _, _ -> Unit }.single()
            val inserted = db.sql("""
                insert into reading (device, boot, seq, measured_ms, milli_c)
                values (?, ?, ?, ?, ?) on conflict (device, boot, seq) do nothing
            """).params(device, boot, seq, measured, temperature).update()
            if (inserted == 0) {
                val same = db.sql("""
                    select measured_ms = ? and milli_c = ? from reading
                    where device = ? and boot = ? and seq = ?
                """).params(measured, temperature, device, boot, seq).query(Boolean::class.java).single()
                if (!same) throw ResponseStatusException(HttpStatus.CONFLICT, "Conflicting reading")
            }
        }
    }

    fun status(device: String, through: Long?): String {
        valid(device.matches(identifier) && (through == null || through > 0))
        return db.sql("select sensor_status(?, ?)::text").param(device).param(through)
            .query(String::class.java).optional()
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
    }
}

@RestController
@RequestMapping("/devices/{device}")
class Devices(private val readings: Readings) {
    @PostMapping("/readings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun submit(@PathVariable device: String, @RequestBody data: JsonNode) =
        readings.accept(device, data)

    @GetMapping("/status", produces = ["application/json"])
    fun status(@PathVariable device: String, @RequestParam(required = false) through: Long?) =
        readings.status(device, through)
}
