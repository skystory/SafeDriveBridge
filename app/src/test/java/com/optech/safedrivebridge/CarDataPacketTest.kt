package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarDataPacketTest {

    /** SafeDriveCarSender docs/PROTOCOL.md 의 예시 그대로 */
    private val protocolExampleJson =
        """{"type":"safedrive-car","version":1,"session":"a99cbff9","seq":45,"sentAtMs":1798432200000,""" +
            """"gpsValid":true,"latitude":37.5666251,"longitude":126.9779692,"altitudeM":38.2,"accuracyM":4.0,""" +
            """"bearingDeg":91.2,"gpsSpeedKmh":61.2,"gpsFixTimeMs":1798432199500,"gpsAgeMs":500,""" +
            """"speedValid":true,"speedKmh":62.5,"speedSource":"hscan"}"""

    @Test
    fun protocolExample_isParsed() {
        val carPacket = CarDataPacket.parse(protocolExampleJson)
        assertNotNull(carPacket)
        carPacket!!
        assertEquals("a99cbff9", carPacket.sessionId)
        assertEquals(45L, carPacket.sequence)
        assertTrue(carPacket.isGpsValid)
        assertEquals(37.5666251, carPacket.latitude!!, 1e-9)
        assertEquals(126.9779692, carPacket.longitude!!, 1e-9)
        assertEquals(38.2, carPacket.altitudeM!!, 1e-9)
        assertEquals(62.5, carPacket.vehicleSpeedKmh!!, 1e-9)
        assertEquals("계기판", carPacket.vehicleSpeedSourceLabel)
    }

    @Test
    fun invalidGpsAndSpeed_giveNulls() {
        val packetJson = """{"type":"safedrive-car","version":1,"session":"s1","seq":1,"sentAtMs":0,""" +
            """"gpsValid":false,"latitude":null,"longitude":null,"altitudeM":null,"accuracyM":null,""" +
            """"bearingDeg":null,"gpsSpeedKmh":null,"gpsFixTimeMs":null,"gpsAgeMs":null,""" +
            """"speedValid":false,"speedKmh":null,"speedSource":null}"""
        val carPacket = CarDataPacket.parse(packetJson)!!
        assertFalse(carPacket.isGpsValid)
        assertNull(carPacket.latitude)
        assertFalse(carPacket.isVehicleSpeedValid)
        assertNull(carPacket.vehicleSpeedKmh)
    }

    @Test
    fun otherTypeVersionOrBrokenJson_isIgnored() {
        assertNull(CarDataPacket.parse("""{"type":"other","version":1,"session":"s","seq":1}"""))
        assertNull(CarDataPacket.parse("""{"type":"safedrive-car","version":2,"session":"s","seq":1}"""))
        assertNull(CarDataPacket.parse("""{"type":"safedrive-car","version":1,"seq":1}"""))
        assertNull(CarDataPacket.parse("SAFEDRIVE_ACK 3"))
        assertNull(CarDataPacket.parse("{"))
    }

    /** 같은 패킷이 직접 전송·브로드캐스트로 두 번 오면 한 번만 받고, 세션이 바뀌면 순번을 처음부터 받는다 */
    @Test
    fun deduplicator_dropsRepeatsAndAcceptsNewSession() {
        val packetDeduplicator = CarPacketDeduplicator()
        val firstPacket = CarDataPacket.parse(protocolExampleJson)!!
        assertTrue(packetDeduplicator.accept(firstPacket))
        assertFalse(packetDeduplicator.accept(firstPacket))
        assertFalse(packetDeduplicator.accept(firstPacket.copy(sequence = 44)))
        assertTrue(packetDeduplicator.accept(firstPacket.copy(sequence = 46)))
        assertTrue(packetDeduplicator.accept(firstPacket.copy(sessionId = "newsession", sequence = 1)))
    }

    /** 차 쪽이 재시작한 뒤 예전 세션 패킷이 늦게 와도 버린다 (두 세션 값이 번갈아 쓰이지 않게) */
    @Test
    fun deduplicator_dropsLatePacketsOfPreviousSession() {
        val packetDeduplicator = CarPacketDeduplicator()
        val oldSessionPacket = CarDataPacket.parse(protocolExampleJson)!!
        assertTrue(packetDeduplicator.accept(oldSessionPacket))
        assertTrue(packetDeduplicator.accept(oldSessionPacket.copy(sessionId = "new", sequence = 1)))
        assertFalse(packetDeduplicator.accept(oldSessionPacket.copy(sequence = 46)))
        assertTrue(packetDeduplicator.accept(oldSessionPacket.copy(sessionId = "new", sequence = 2)))
    }

    /** 같은 세션인데 순번을 처음부터 다시 세면(크게 줄면) 계속 버리지 않고 받는다 */
    @Test
    fun deduplicator_acceptsSequenceRestartInSameSession() {
        val packetDeduplicator = CarPacketDeduplicator()
        val basePacket = CarDataPacket.parse(protocolExampleJson)!!.copy(sequence = 500)
        assertTrue(packetDeduplicator.accept(basePacket))
        assertFalse(packetDeduplicator.accept(basePacket.copy(sequence = 470)))
        assertTrue(packetDeduplicator.accept(basePacket.copy(sequence = 1)))
        assertTrue(packetDeduplicator.accept(basePacket.copy(sequence = 2)))
    }

    /** 범위를 벗어난 차속(음수·터무니없는 값)은 차속 없음으로 본다 */
    @Test
    fun implausibleVehicleSpeed_isTreatedAsInvalid() {
        fun packetWithSpeed(speedText: String) =
            CarDataPacket.parse(protocolExampleJson.replace("\"speedKmh\":62.5", "\"speedKmh\":$speedText"))!!

        for (implausibleSpeedText in listOf("-5.0", "999.0")) {
            val carPacket = packetWithSpeed(implausibleSpeedText)
            assertFalse(carPacket.isVehicleSpeedValid)
            assertNull(carPacket.vehicleSpeedKmh)
        }
        val stoppedPacket = packetWithSpeed("0.0")
        assertTrue(stoppedPacket.isVehicleSpeedValid)
        assertEquals(0.0, stoppedPacket.vehicleSpeedKmh!!, 1e-9)
    }
}
