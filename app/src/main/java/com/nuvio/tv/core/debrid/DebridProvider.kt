package com.nuvio.tv.core.debrid

import com.nuvio.tv.domain.model.DebridSettings

data class DebridProvider(
    val id: String,
    val displayName: String,
    val shortName: String,
    val visibleInUi: Boolean = true,
    val authMethod: DebridProviderAuthMethod = DebridProviderAuthMethod.ApiKey,
    val capabilities: Set<DebridProviderCapability> = emptySet()
)

data class DebridServiceCredential(
    val provider: DebridProvider,
    val apiKey: String
)

enum class DebridProviderCapability {
    ClientResolve,
    LocalTorrentCacheCheck,
    LocalTorrentResolve,
    CloudLibrary
}

enum class DebridProviderAuthMethod {
    ApiKey,
    DeviceCode
}

object DebridProviders {
    const val TORBOX_ID = "torbox"
    const val PREMIUMIZE_ID = "premiumize"
    const val REAL_DEBRID_ID = "realdebrid"

    val Torbox = DebridProvider(
        id = TORBOX_ID,
        displayName = "Torbox",
        shortName = "TB",
        authMethod = DebridProviderAuthMethod.DeviceCode,
        capabilities = setOf(
            DebridProviderCapability.ClientResolve,
            DebridProviderCapability.LocalTorrentCacheCheck,
            DebridProviderCapability.LocalTorrentResolve,
            DebridProviderCapability.CloudLibrary
        )
    )

    val Premiumize = DebridProvider(
        id = PREMIUMIZE_ID,
        displayName = "Premiumize",
        shortName = "PM",
        authMethod = DebridProviderAuthMethod.DeviceCode,
        capabilities = setOf(
            DebridProviderCapability.ClientResolve,
            DebridProviderCapability.LocalTorrentCacheCheck,
            DebridProviderCapability.LocalTorrentResolve,
            DebridProviderCapability.CloudLibrary
        )
    )

    /**
     * Fork: Real-Debrid is a full Instant provider. It cannot be asked what it has cached, so a
     * torrent counts as instant on it only when it is already downloaded in the account; anything
     * else is tried when it is played and removed again if Real-Debrid would have to download it.
     */
    val RealDebrid = DebridProvider(
        id = REAL_DEBRID_ID,
        displayName = "Real-Debrid",
        shortName = "RD",
        authMethod = DebridProviderAuthMethod.DeviceCode,
        capabilities = setOf(
            DebridProviderCapability.ClientResolve,
            DebridProviderCapability.LocalTorrentResolve
        )
    )

    private val registered = listOf(Torbox, Premiumize, RealDebrid)

    fun all(): List<DebridProvider> = registered

    fun visible(): List<DebridProvider> = registered.filter { it.visibleInUi }

    fun byId(id: String?): DebridProvider? {
        val normalized = id?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return registered.firstOrNull { it.id.equals(normalized, ignoreCase = true) }
    }

    fun isSupported(id: String?): Boolean = byId(id) != null

    fun isVisible(id: String?): Boolean = byId(id)?.visibleInUi == true

    fun instantName(id: String?): String = "${displayName(id)} Instant"

    fun addonId(id: String?): String =
        "debrid:${byId(id)?.id ?: id?.trim().orEmpty().ifBlank { "unknown" }}"

    fun displayName(id: String?): String {
        return byId(id)?.displayName ?: id.toFallbackDisplayName()
    }

    fun shortName(id: String?): String {
        return byId(id)?.shortName ?: id?.trim()?.takeIf { it.isNotBlank() }?.uppercase().orEmpty()
    }

    fun configuredServices(settings: DebridSettings): List<DebridServiceCredential> =
        registered.mapNotNull { provider ->
            settings.apiKeyFor(provider.id)
                .trim()
                .takeIf { provider.visibleInUi && it.isNotBlank() }
                ?.let { apiKey -> DebridServiceCredential(provider, apiKey) }
        }

    fun configuredResolverServices(settings: DebridSettings): List<DebridServiceCredential> =
        configuredServices(settings).filter { credential ->
            credential.provider.supports(DebridProviderCapability.ClientResolve) ||
                credential.provider.supports(DebridProviderCapability.LocalTorrentResolve)
        }

    fun preferredResolverService(settings: DebridSettings): DebridServiceCredential? {
        val services = configuredResolverServices(settings)
        if (services.isEmpty()) return null
        val preferredId = byId(settings.preferredResolverProviderId)?.id
        return services.firstOrNull { it.provider.id == preferredId } ?: services.firstOrNull()
    }

    /** Connected resolver accounts, the preferred one first, then the others in registry order. */
    fun orderedResolverServices(settings: DebridSettings): List<DebridServiceCredential> {
        val services = configuredResolverServices(settings)
        val preferred = preferredResolverService(settings) ?: return services
        return listOf(preferred) + services.filter { it.provider.id != preferred.provider.id }
    }

    /**
     * Fork: every connected account that can play a torrent an add-on gives without a service, in
     * the preferred order. They are all used at once: each is asked what it has, and a torrent plays
     * from the first that has it.
     */
    fun localTorrentServices(settings: DebridSettings): List<DebridServiceCredential> =
        orderedResolverServices(settings)
            .filter { it.provider.supports(DebridProviderCapability.LocalTorrentResolve) }

    /** Whether [name] is the add-on name the app gives the links it makes itself with a debrid key. */
    fun isInstantName(name: String?): Boolean {
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return registered.any { instantName(it.id).equals(trimmed, ignoreCase = true) }
    }

    fun configuredSourceNames(settings: DebridSettings): List<String> {
        return configuredServices(settings).map { instantName(it.provider.id) }
    }

    private fun String?.toFallbackDisplayName(): String {
        val value = this?.trim()?.takeIf { it.isNotBlank() } ?: return "Debrid"
        return value
            .replace('-', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.lowercase().replaceFirstChar { it.titlecase() }
            }
            .ifBlank { "Debrid" }
    }
}

fun DebridProvider.supports(capability: DebridProviderCapability): Boolean =
    capability in capabilities
