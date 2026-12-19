package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsCatalogueStatus
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.executableProfile
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import java.io.Closeable
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSetupTest {
    private val dns = DnsCatalogue.load { File(checkNotNull(System.getProperty("presto.dnsCatalogue"))).readText() }
    private val programmes = ProgrammeCatalogue.load {
        File(checkNotNull(System.getProperty("presto.programmeCatalogue"))).readText()
    }

    @Test
    fun initialisationOccursOnceAndSupersededMaterialCannotBeReceived() {
        val setup = PlaybackSetup(dns)
        assertEquals(AutomaticPlaybackNetwork, setup.confirmed.network)
        assertEquals(CurrentNetworkDns, setup.confirmed.dns)
        val initial = requireNotNull(setup.initialRandom(programmes, { 0 }, Random(42)))
        var cancelled = false
        initial.control.during({ cancelled = true }) {
            assertNull(setup.initialRandom(programmes, { 0 }))
            setup.confirmCurrentNetworkDns()
            assertNotNull(initial.nextProgramme())
            val replacement = setup.explicitRandom(programmes, null, { 0 })
            assertTrue(cancelled)
            assertNull(initial.nextPreview())
            assertNotNull(replacement.nextProgramme())
            setup.close()
            assertTrue(replacement.control.stopped != null)
        }
    }

    @Test
    fun confirmsOnlyTheExactCatalogueProfileAndRetainsItWhenPolicyChanges() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val unsettled = requireNotNull(setup.proposeDns("hinet/udp/4"))
        assertFalse(setup.confirmDns(unsettled))
        networks.update(observed())
        assertNull(setup.proposeDns("hinet"))
        val legacy = dns.profiles.first { it.status == DnsCatalogueStatus.LEGACY }
        assertNull(setup.proposeDns(legacy.id))
        val exact = requireNotNull(setup.proposeDns("hinet/udp/4"))
        assertTrue(setup.confirmDns(exact))
        val confirmed = setup.confirmed.dns as ResolverProfile
        assertEquals("hinet/udp/4", confirmed.id)
        assertEquals("168.95.1.1", confirmed.address?.hostAddress)

        val previous = requireNotNull(setup.proposeDns("hinet/tcp/4"))
        networks.update(observed(policy = LocalPrivateDns(true)))
        assertFalse(setup.confirmDns(previous))
        assertEquals(confirmed, setup.confirmed.dns)
        assertEquals(PlaybackDnsValidity.INCOMPATIBLE, setup.dnsValidity)
        networks.update()
        assertEquals(PlaybackDnsValidity.PENDING, setup.dnsValidity)
        assertEquals(confirmed, setup.confirmed.dns)
    }

    @Test
    fun ordinaryServiceUsesItsExactActiveUdpIpv4ProfileAcrossTheCatalogue() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        networks.update(observed())
        val active = dns.services.filter { it.status == DnsCatalogueStatus.ACTIVE }
        assertEquals(12, active.size)
        for (service in active) {
            val exact = service.profiles.single {
                it.status == DnsCatalogueStatus.ACTIVE && it.protocol == DnsProtocol.UDP && it.family == 4
            }
            val option = setup.state.value.dnsServices.single { it.id == service.id }
            assertEquals(exact.id, option.defaultProfile?.id)
            assertTrue(setup.confirmOrdinaryDns(service.id))
            assertEquals(service.executableProfile(exact), setup.confirmed.dns)
        }
        setup.confirmCurrentNetworkDns()
        assertSame(CurrentNetworkDns, setup.confirmed.dns)
    }

    @Test
    fun ordinaryServiceRefusesAbsentLegacyPendingAndIncompatibleDefaultsWithoutFallback() {
        val service = dns.services.single { it.id == "hinet" }
        val missing = dns.services.single { it.id == "dnspod" }
        val catalogue = dns.copy(services = dns.services.map { item ->
            when (item) {
                service -> item.copy(profiles = item.profiles.map {
                    if (it.protocol == DnsProtocol.UDP && it.family == 4) it.copy(status = DnsCatalogueStatus.LEGACY) else it
                })
                missing -> item.copy(profiles = item.profiles.filterNot { it.protocol == DnsProtocol.UDP && it.family == 4 })
                else -> item
            }
        })
        val setup = PlaybackSetup(catalogue)
        val networks = SetupNetworkFixture(setup)
        networks.update(observed())
        assertTrue(setup.confirmOrdinaryDns("cloudflare"))
        val confirmed = setup.confirmed
        assertFalse(setup.confirmOrdinaryDns("hinet"))
        assertNull(setup.state.value.dnsServices.single { it.id == "hinet" }.defaultProfile)
        assertNotNull(setup.proposeDns("hinet/tcp/4"))
        assertFalse(setup.confirmOrdinaryDns("dnspod"))
        assertFalse(setup.confirmOrdinaryDns("missing"))
        assertFalse(setup.confirmOrdinaryDns(dns.services.first { it.status == DnsCatalogueStatus.LEGACY }.id))
        networks.change()
        assertFalse(setup.confirmOrdinaryDns("google"))
        networks.update(observed(policy = LocalPrivateDns(null)))
        assertFalse(setup.confirmOrdinaryDns("google"))
        networks.update(observed(policy = LocalPrivateDns(true, "dns.google")))
        assertFalse(setup.confirmOrdinaryDns("google"))
        assertSame(confirmed, setup.confirmed)
    }

    @Test
    fun privateDnsEvidenceDoesNotAssumeBootstrapOrConflateUnavailableObservationWithOlderApis() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        networks.update(observed(policy = LocalPrivateDns(true)))
        val dynamic = requireNotNull(setup.proposeDns("dnspod/doh/4"))
        assertFalse(setup.confirmDns(dynamic))
        assertEquals(CurrentNetworkDns, setup.confirmed.dns)

        networks.update(observed(policy = LocalPrivateDns(null)))
        assertFalse(setup.confirmDns(requireNotNull(setup.proposeDns("hinet/udp/4"))))
        val olderSetup = PlaybackSetup(dns)
        SetupNetworkFixture(olderSetup, canObservePrivateDns = false).update(observed(policy = LocalPrivateDns(null)))
        assertTrue(olderSetup.confirmDns(requireNotNull(olderSetup.proposeDns("hinet/udp/4"))))
    }

    @Test
    fun currentObservationsAndCatalogueWorkSurviveReentryAndNetworkRevalidation() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        networks.update(observed())
        val initial = requireNotNull(setup.initialRandom(programmes, { 0 }))
        val candidate = requireNotNull(setup.proposeDns("hinet/udp/4"))
        setup.cancelDns(candidate)
        networks.update(observed())
        assertNull(setup.initialRandom(programmes, { 0 }))
        assertNotNull(initial.nextProgramme())
        assertNull(initial.control.stopped)

        networks.update(observed())
        assertNull(initial.control.stopped)
        assertEquals(CurrentNetworkDns, setup.confirmed.dns)
    }

    @Test
    fun automaticFollowsTheEligibleDefaultAndOnlyUsesAnUnambiguousFallback() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val wifi = observed()
        val ethernet = observed(2, isDefault = false, transport = "Ethernet", policy = LocalPrivateDns(true))
        networks.update(wifi, ethernet)
        val profile = requireNotNull(setup.proposeDns("hinet/udp/4"))
        networks.update(wifi.copy(isDefault = false), ethernet.copy(isDefault = true))
        assertFalse(setup.confirmDns(profile))
        assertFalse(setup.confirmDns(requireNotNull(setup.proposeDns("hinet/udp/4"))))
        assertEquals(AutomaticPlaybackNetwork, setup.confirmed.network)
        networks.update(wifi.copy(isDefault = false), ethernet)
        assertEquals(SetupNetworkAvailability.AMBIGUOUS, setup.networkAvailability)
        networks.update(wifi.copy(link = null), ethernet)
        assertEquals(SetupNetworkAvailability.AVAILABLE, setup.networkAvailability)
        assertSame(AutomaticPlaybackNetwork, setup.confirmed.network)
        networks.update(wifi.copy(isDefault = false))
        assertEquals(SetupNetworkAvailability.AVAILABLE, setup.networkAvailability)
        assertEquals(PlaybackDnsValidity.POLICY_COMPATIBLE, setup.dnsValidity)
    }

    @Test
    fun explicitTargetSurvivesDefaultChangesAndRetainsTheRequestAcrossAmbiguousReplacement() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val wifi = observed()
        val ethernet = observed(2, isDefault = false, transport = "Ethernet", policy = LocalPrivateDns(true))
        networks.update(wifi, ethernet)
        val target = setup.networkCandidates.first()
        assertTrue(setup.confirmNetwork(target))
        val candidate = requireNotNull(setup.proposeDns("hinet/udp/4"))
        networks.update(wifi.copy(isDefault = false), ethernet.copy(isDefault = true))
        assertTrue(setup.confirmDns(candidate))
        val confirmed = setup.confirmed
        networks.lose(wifi.connection)
        assertEquals(SetupNetworkAvailability.UNAVAILABLE, setup.networkAvailability)
        assertEquals(PlaybackDnsValidity.PENDING, setup.dnsValidity)
        networks.update(wifi.copy(isDefault = false), ethernet.copy(isDefault = true))
        assertFalse(target in setup.networkCandidates)

        networks.available(wifi.connection)
        networks.update(wifi, observed(3, isDefault = false))
        assertSame(confirmed, setup.confirmed)
        assertEquals(SetupNetworkAvailability.UNAVAILABLE, setup.networkAvailability)
        assertFalse(setup.confirmNetwork(target))
        assertEquals(2, setup.networkCandidates.size)
        val replacement = setup.networkCandidates.first()
        assertNotSame(target, replacement)
        assertTrue(setup.confirmNetwork(replacement))
        assertSame(confirmed.dns, setup.confirmed.dns)
        assertEquals(PlaybackDnsValidity.POLICY_COMPATIBLE, setup.dnsValidity)
    }

    @Test
    fun bindingCarriesTheSelectedConnectionAndRejectsObsoleteNetworkDnsEvidence() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val wifi = observed()
        val ethernet = observed(2, isDefault = false, transport = "Ethernet")
        networks.update(wifi, ethernet)
        val automatic = setup.state.value
        val automaticBinding = requireNotNull(setup.receiveNetworkBinding(automatic, Int::class.javaObjectType))
        assertEquals(wifi.connection, automaticBinding.network)
        assertFalse(automaticBinding.explicitlySelected)

        assertTrue(setup.confirmNetwork(setup.networkCandidates.last()))
        assertNull(setup.receiveNetworkBinding(automatic, Int::class.javaObjectType))
        val explicit = setup.state.value
        assertEquals(ethernet.connection, setup.receiveNetworkBinding(explicit, Int::class.javaObjectType)?.network)
        assertTrue(setup.confirmOrdinaryDns("hinet"))
        assertNull(setup.receiveNetworkBinding(explicit, Int::class.javaObjectType))
        val custom = setup.state.value
        val binding = requireNotNull(setup.receiveNetworkBinding(custom, Int::class.javaObjectType))
        assertTrue(binding.explicitlySelected)
        assertEquals("hinet/udp/4", binding.dns.id)
        assertTrue(binding.matches(ethernet.connection, requireNotNull(ethernet.link), custom.networkRequest.dns))
        networks.queueUpdate(wifi, ethernet.copy(connection = 3, isDefault = true))
        assertNull(setup.receiveNetworkBinding(custom, Int::class.javaObjectType))
        networks.update(wifi, ethernet.copy(connection = 3, isDefault = true))
        assertNull(setup.receiveNetworkBinding(setup.state.value, Int::class.javaObjectType))
    }

    @Test
    fun missingLinkAndVpnSuspendQualificationWithoutChangingTheConfirmedTarget() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val wifi = observed()
        networks.update(wifi)
        val target = setup.networkCandidates.single()
        assertTrue(setup.confirmNetwork(target))
        val candidate = requireNotNull(setup.proposeDns("hinet/udp/4"))
        networks.update(wifi.copy(link = null))
        assertEquals(SetupNetworkAvailability.PENDING, setup.networkAvailability)
        assertEquals(PlaybackDnsValidity.PENDING, setup.dnsValidity)
        networks.update(wifi, vpn = VpnObservation.UNKNOWN)
        assertEquals(SetupNetworkAvailability.PENDING, setup.networkAvailability)
        networks.detectVpn()
        assertEquals(SetupNetworkAvailability.VPN_BLOCKED, setup.networkAvailability)
        assertTrue(setup.networkCandidates.isEmpty())
        networks.update(wifi)
        assertSame(target, setup.networkCandidates.single())
        assertSame(target, setup.confirmed.network)
        assertFalse(setup.confirmDns(candidate))
    }

    @Test
    fun onlyApplicableConfiguredResolverChangesInvalidateAnEncryptedProfileCandidate() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        val wifi = observed(policy = LocalPrivateDns(true), configuredDns = listOf("8.8.8.8"))
        networks.update(wifi)
        val candidate = requireNotNull(setup.proposeDns("google/dot/4"))
        networks.update(wifi.copy(link = requireNotNull(wifi.link).copy(configuredDns = listOf("8.8.8.8", "8.8.4.4"))))
        assertTrue(setup.confirmDns(candidate))
        val exact = setup.confirmed.dns
        val previous = requireNotNull(setup.proposeDns("google/doh/4"))
        networks.update(wifi.copy(link = requireNotNull(wifi.link).copy(configuredDns = listOf("8.8.4.4"))))
        assertEquals(PlaybackDnsValidity.INCOMPATIBLE, setup.dnsValidity)
        networks.update(wifi)
        assertFalse(setup.confirmDns(previous))
        assertSame(exact, setup.confirmed.dns)
        networks.update(observed(policy = LocalPrivateDns(true, "dns.google")))
        assertEquals(PlaybackDnsValidity.POLICY_COMPATIBLE, setup.dnsValidity)
        networks.update(observed(policy = LocalPrivateDns(true, "resolver.example")))
        assertEquals(PlaybackDnsValidity.INCOMPATIBLE, setup.dnsValidity)
        setup.confirmCurrentNetworkDns()
        assertSame(CurrentNetworkDns, setup.confirmed.dns)
        assertEquals(PlaybackDnsValidity.POLICY_COMPATIBLE, setup.dnsValidity)
    }

    @Test
    fun closeUnsubscribesAndRejectsQueuedAndLateNetworkResults() {
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        networks.update(observed())
        val candidate = requireNotNull(setup.proposeDns("hinet/udp/4"))
        networks.change()
        val reads = networks.reads
        setup.close()
        networks.detectVpn()
        networks.lose(1)
        networks.update(observed(2))
        assertEquals(1, networks.closes)
        assertEquals(reads, networks.reads)
        assertTrue(setup.networkCandidates.isEmpty())
        assertEquals(SetupNetworkAvailability.PENDING, setup.networkAvailability)
        assertFalse(setup.confirmDns(candidate))
    }
}

internal class SetupNetworkFixture(setup: PlaybackSetup, canObservePrivateDns: Boolean = true) {
    private var snapshot = SetupNetworkSnapshot<Int>(VpnObservation.NOT_DETECTED, emptyList())
    private val queue = ArrayDeque<() -> Unit>()
    private lateinit var changed: () -> Unit
    private lateinit var lost: (Int) -> Unit
    private lateinit var available: (Int) -> Unit
    private lateinit var vpnDetected: () -> Unit
    var reads = 0
        private set
    var closes = 0
        private set

    init {
        setup.observeNetworks({ reads++; snapshot }, queue::addLast, canObservePrivateDns) { changed, lost, available, vpn ->
            this.changed = changed
            this.lost = lost
            this.available = available
            vpnDetected = vpn
            Closeable { closes++ }
        }
    }

    fun change() = changed()
    fun lose(connection: Int) = lost(connection)
    fun available(connection: Int) = available.invoke(connection)
    fun detectVpn() = vpnDetected()

    fun update(vararg physical: SetupObservedNetwork<Int>, vpn: VpnObservation = VpnObservation.NOT_DETECTED) {
        queueUpdate(*physical, vpn = vpn)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
    }

    fun queueUpdate(vararg physical: SetupObservedNetwork<Int>, vpn: VpnObservation = VpnObservation.NOT_DETECTED) {
        snapshot = SetupNetworkSnapshot(vpn, physical.toList())
        changed()
    }
}

internal fun observed(
    connection: Int = 1,
    isDefault: Boolean = true,
    transport: String = "Wi-Fi",
    policy: LocalPrivateDns = LocalPrivateDns(false),
    configuredDns: List<String> = emptyList(),
) = SetupObservedNetwork(connection, transport, isDefault,
    LocalLinkDetails(null, emptyList(), configuredDns, policy, emptyList()))
