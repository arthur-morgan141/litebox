package com.litebox.core.database

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.db.SqlDriver
import com.litebox.core.database.litebox.Endpoint as DbEndpoint
import com.litebox.core.database.litebox.LiteApp as DbLiteApp
import com.litebox.core.database.litebox.LiteAppSubset
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.litebox.SandboxMetadata as DbSandboxMetadata
import com.litebox.core.database.litebox.Tag as DbTag
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppSummary
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxMetadata
import com.litebox.core.model.Tag
import com.litebox.core.model.UserScriptRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Portable export snapshot of a persisted Lite-App and its attached endpoints, tags, and UserScripts. */
data class LiteAppExportBundle(
    val liteApp: LiteApp,
    val endpoints: List<Endpoint>,
    val tagNames: List<String>,
    val userScripts: List<UserScriptRef>,
)

/** Import/restore snapshot used to create or overwrite a persisted Lite-App and its attached child rows. */
data class LiteAppRestoreBundle(
    val liteApp: LiteApp,
    val endpoints: List<Endpoint>,
    val tagNames: List<String>,
    val userScripts: List<UserScriptRef>,
)

/** Sole repository owning `LiteApp`, `Endpoint`, `Tag`, `UserScript`, `PendingUrl`, and `SandboxMetadata` persistence in `litebox.db`. */
class LiteAppRepository(
    private val database: LiteBoxDatabase,
    private val driver: SqlDriver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val liteAppQueries get() = database.liteAppQueries
    private val pendingUrlQueries get() = database.pendingUrlQueries
    private val sandboxMetadataQueries get() = database.sandboxMetadataQueries

    /** Emits ordered home Lite-App summaries excluding the reserved `DEFAULT` row. */
    fun observeHomeLiteApps(): Flow<List<LiteAppSummary>> =
        liteAppQueries.liteAppsForHome()
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows -> rows.map { it.toSummary() } }

    /** Emits all persisted [LiteApp] records excluding the reserved `DEFAULT` row. */
    fun observeAllLiteApps(): Flow<List<LiteApp>> =
        liteAppQueries.getAllLiteApps()
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows -> rows.map { it.toDomain() } }

    /** Returns the full [LiteApp] matching [key], or `null` if absent. */
    suspend fun getByKey(key: String): LiteApp? = withContext(ioDispatcher) {
        liteAppQueries.findLiteAppByKey(key).executeAsOneOrNull()?.toDomain()
    }

    /** Returns the first [LiteApp] whose `startUrl` matches [startUrl], or `null` if absent. */
    suspend fun getByStartUrl(startUrl: String): LiteApp? = withContext(ioDispatcher) {
        liteAppQueries.findLiteAppByStartUrl(startUrl).executeAsList().firstOrNull()?.toDomain()
    }

    /** Returns all persisted Lite-Apps excluding the reserved `DEFAULT` row. */
    suspend fun getAllLiteApps(): List<LiteApp> = withContext(ioDispatcher) {
        liteAppQueries.getAllLiteApps().executeAsList().map { it.toDomain() }
    }

    /** Returns Lite-App summaries assigned to [sandbox], treating `NULL`/`""` as [Sandbox.DEFAULT]. */
    suspend fun getLiteAppsInSandbox(sandbox: Sandbox): List<LiteAppSummary> = withContext(ioDispatcher) {
        liteAppQueries.getLiteAppsInSandbox(sandbox.suffix).executeAsList().map { it.toSummary() }
    }

    /** Returns WebView settings for [key], falling back to default [CoreWebViewSettings] when unset. */
    suspend fun getSettings(key: String = DEFAULT_LITE_APP_KEY): CoreWebViewSettings = withContext(ioDispatcher) {
        liteAppQueries.getSettings(key).executeAsOneOrNull()?.settings ?: CoreWebViewSettings()
    }

    /** Returns runtime permissions for [key], falling back to default [Permissions] when unset. */
    suspend fun getPermissions(key: String = DEFAULT_LITE_APP_KEY): Permissions = withContext(ioDispatcher) {
        liteAppQueries.getPermissions(key).executeAsOneOrNull()?.permissions ?: Permissions()
    }

    /** Inserts or updates [liteApp] using `ON CONFLICT(key) DO UPDATE` so FK child rows are preserved. */
    suspend fun upsertLiteApp(liteApp: LiteApp) = withContext(ioDispatcher) {
        liteAppQueries.upsertLiteApp(
            key = liteApp.key,
            name = liteApp.name,
            startUrl = liteApp.startUrl,
            sandbox = liteApp.sandbox,
            themeColorHex = liteApp.themeColorHex,
            displayOrder = liteApp.displayOrder,
            priority = liteApp.priority,
            settings = liteApp.settings,
            permissions = liteApp.permissions,
        )
    }

    /** Updates the home display sort position of Lite-App [key]. */
    suspend fun updateDisplayOrder(key: String, displayOrder: Long?) = withContext(ioDispatcher) {
        liteAppQueries.updateDisplayOrder(displayOrder = displayOrder, key = key)
    }

    /** Persists contiguous `0..N-1` home display positions for [orderedKeys] inside one transaction. */
    suspend fun reorderLiteApps(orderedKeys: List<String>) = withContext(ioDispatcher) {
        if (orderedKeys.isEmpty()) return@withContext
        database.transaction {
            orderedKeys.forEachIndexed { index, key ->
                liteAppQueries.updateDisplayOrder(displayOrder = index.toLong(), key = key)
            }
        }
    }

    /** Assigns Lite-App [key] to isolation profile [sandbox]. */
    suspend fun updateSandbox(key: String, sandbox: Sandbox) = withContext(ioDispatcher) {
        liteAppQueries.updateSandbox(sandbox = sandbox.suffix, key = key)
    }

    /** Persists [settings] for [key], creating the reserved `DEFAULT` row if absent. */
    suspend fun updateSettings(key: String, settings: CoreWebViewSettings) = withContext(ioDispatcher) {
        database.transaction {
            if (key == DEFAULT_LITE_APP_KEY && liteAppQueries.findLiteAppByKey(key).executeAsOneOrNull() == null) {
                liteAppQueries.upsertLiteApp(
                    key = DEFAULT_LITE_APP_KEY,
                    name = DEFAULT_LITE_APP_KEY,
                    startUrl = "",
                    sandbox = null,
                    themeColorHex = null,
                    displayOrder = null,
                    priority = null,
                    settings = settings,
                    permissions = Permissions(),
                )
            } else {
                liteAppQueries.updateSettings(settings = settings, key = key)
            }
        }
    }

    /** Persists [permissions] for [key], creating the reserved `DEFAULT` row if absent. */
    suspend fun updatePermissions(key: String, permissions: Permissions) = withContext(ioDispatcher) {
        database.transaction {
            if (key == DEFAULT_LITE_APP_KEY && liteAppQueries.findLiteAppByKey(key).executeAsOneOrNull() == null) {
                liteAppQueries.upsertLiteApp(
                    key = DEFAULT_LITE_APP_KEY,
                    name = DEFAULT_LITE_APP_KEY,
                    startUrl = "",
                    sandbox = null,
                    themeColorHex = null,
                    displayOrder = null,
                    priority = null,
                    settings = CoreWebViewSettings(),
                    permissions = permissions,
                )
            } else {
                liteAppQueries.updatePermissions(permissions = permissions, key = key)
            }
        }
    }

    /** Deletes Lite-App [key], cascade-deleting child endpoints, tag links, and user scripts. */
    suspend fun deleteLiteAppByKey(key: String) = withContext(ioDispatcher) {
        liteAppQueries.deleteLiteAppByKey(key)
    }

    /** Returns ordered endpoints of [role] attached to [liteAppKey]. */
    suspend fun getEndpoints(liteAppKey: String, role: EndpointRole): List<Endpoint> = withContext(ioDispatcher) {
        liteAppQueries.getEndpointsForLiteAppByRole(role = role, liteAppKey = liteAppKey)
            .executeAsList()
            .map { it.toDomain() }
    }

    /** Returns all endpoints attached to [liteAppKey] across all roles. */
    suspend fun getAllEndpoints(liteAppKey: String): List<Endpoint> = withContext(ioDispatcher) {
        liteAppQueries.getAllEndpointsForLiteApp(liteAppKey = liteAppKey)
            .executeAsList()
            .map { it.toDomain() }
    }

    /** Returns the total number of persisted endpoints across all saved Lite-Apps. */
    suspend fun countAllEndpoints(): Int = withContext(ioDispatcher) {
        database.transactionWithResult {
            liteAppQueries.getAllLiteApps().executeAsList().sumOf { app ->
                liteAppQueries.getAllEndpointsForLiteApp(app.key).executeAsList().size
            }
        }
    }

    /** Inserts [endpoint], ignoring duplicate `(liteAppKey, role, url)` tuples. */
    suspend fun insertEndpoint(endpoint: Endpoint) = withContext(ioDispatcher) {
        liteAppQueries.insertEndpoint(
            liteAppKey = endpoint.liteAppKey,
            role = endpoint.role,
            url = endpoint.url,
            enabled = if (endpoint.enabled) 1L else 0L,
            name = endpoint.name,
            selector = endpoint.selector,
            displayOrder = endpoint.displayOrder,
        )
    }

    /** Updates an existing [endpoint] row matched by [Endpoint.id]. */
    suspend fun updateEndpoint(endpoint: Endpoint) = withContext(ioDispatcher) {
        liteAppQueries.updateEndpoint(
            liteAppKey = endpoint.liteAppKey,
            role = endpoint.role,
            url = endpoint.url,
            enabled = if (endpoint.enabled) 1L else 0L,
            name = endpoint.name,
            selector = endpoint.selector,
            displayOrder = endpoint.displayOrder,
            id = endpoint.id,
        )
    }

    /** Toggles the enabled state of endpoint [id]. */
    suspend fun setEndpointEnabled(id: Long, enabled: Boolean) = withContext(ioDispatcher) {
        liteAppQueries.setEndpointEnabled(enabled = if (enabled) 1L else 0L, id = id)
    }

    /** Deletes endpoint [id]. */
    suspend fun deleteEndpoint(id: Long) = withContext(ioDispatcher) {
        liteAppQueries.deleteEndpointById(id)
    }

    /** Returns all defined tags sorted by `displayOrder` and `name`. */
    suspend fun getAllTags(): List<Tag> = withContext(ioDispatcher) {
        liteAppQueries.getAllTags().executeAsList().map { it.toDomain() }
    }

    /** Inserts a tag with [name] and optional [displayOrder], ignoring duplicate names. */
    suspend fun insertTag(name: String, displayOrder: Long? = null) = withContext(ioDispatcher) {
        liteAppQueries.insertTag(name = name, displayOrder = displayOrder)
    }

    /** Updates the display [name] and [displayOrder] of tag [id]. */
    suspend fun updateTag(id: Long, name: String, displayOrder: Long?) = withContext(ioDispatcher) {
        liteAppQueries.updateTag(name = name, displayOrder = displayOrder, id = id)
    }

    /** Persists contiguous `0..N-1` sort positions for [orderedTags] inside one transaction. */
    suspend fun reorderTags(orderedTags: List<Tag>) = withContext(ioDispatcher) {
        if (orderedTags.isEmpty()) return@withContext
        database.transaction {
            orderedTags.forEachIndexed { index, tag ->
                liteAppQueries.updateTag(
                    name = tag.name,
                    displayOrder = index.toLong(),
                    id = tag.id,
                )
            }
        }
    }

    /** Returns ordered tag names assigned to Lite-App [liteAppKey]. */
    suspend fun getTagNamesForLiteApp(liteAppKey: String): List<String> = withContext(ioDispatcher) {
        liteAppQueries.getTagNamesForLiteApp(liteAppKey).executeAsList()
    }

    /** Returns ordered Lite-App keys assigned to tag [tagId]. */
    suspend fun getLiteAppKeysForTag(tagId: Long): List<String> = withContext(ioDispatcher) {
        liteAppQueries.getLiteAppKeysForTag(tagId).executeAsList()
    }

    /** Returns an atomic mapping of each Lite-App key to its assigned tag IDs. */
    suspend fun getTagIdsByLiteApp(): Map<String, Set<Long>> = withContext(ioDispatcher) {
        database.transactionWithResult {
            val result = linkedMapOf<String, MutableSet<Long>>()
            for (tag in liteAppQueries.getAllTags().executeAsList()) {
                for (liteAppKey in liteAppQueries.getLiteAppKeysForTag(tag._id).executeAsList()) {
                    result.getOrPut(liteAppKey) { linkedSetOf() }.add(tag._id)
                }
            }
            result.mapValues { (_, ids) -> ids.toSet() }
        }
    }

    /** Associates tag [tagId] with Lite-App [liteAppKey], ignoring existing links. */
    suspend fun addTagToLiteApp(liteAppKey: String, tagId: Long) = withContext(ioDispatcher) {
        liteAppQueries.addTagToLiteApp(liteAppKey = liteAppKey, tagId = tagId)
    }

    /** Removes the association between Lite-App [liteAppKey] and tag [tagId]. */
    suspend fun removeTagFromLiteApp(liteAppKey: String, tagId: Long) = withContext(ioDispatcher) {
        liteAppQueries.removeTagFromLiteApp(liteAppKey = liteAppKey, tagId = tagId)
    }

    /** Deletes tag [tagId] and cascades removal of its `LiteAppTag` links. */
    suspend fun deleteTag(tagId: Long) = withContext(ioDispatcher) {
        liteAppQueries.deleteTagById(tagId)
    }

    /** Returns all UserScript references attached to [liteAppKey]. */
    suspend fun getUserScriptsForLiteApp(liteAppKey: String): List<UserScriptRef> = withContext(ioDispatcher) {
        liteAppQueries.getUserScriptsForLiteApp(liteAppKey).executeAsList()
    }

    /** Attaches [script] to Lite-App [liteAppKey], ignoring duplicates. */
    suspend fun addUserScriptToLiteApp(liteAppKey: String, script: UserScriptRef) = withContext(ioDispatcher) {
        liteAppQueries.addUserScriptToLiteApp(liteAppKey = liteAppKey, userScriptFile = script)
    }

    /** Detaches [script] from Lite-App [liteAppKey]. */
    suspend fun removeUserScriptFromLiteApp(liteAppKey: String, script: UserScriptRef) = withContext(ioDispatcher) {
        liteAppQueries.removeUserScriptFromLiteApp(liteAppKey = liteAppKey, userScriptFile = script)
    }

    /** Returns an atomic mapping of each attached UserScript filename to non-`DEFAULT` Lite-App keys. */
    suspend fun getUserScriptAttachmentsByFileName(): Map<String, Set<String>> = withContext(ioDispatcher) {
        database.transactionWithResult {
            val result = linkedMapOf<String, MutableSet<String>>()
            for (app in liteAppQueries.getAllLiteApps().executeAsList()) {
                for (scriptRef in liteAppQueries.getUserScriptsForLiteApp(app.key).executeAsList()) {
                    result.getOrPut(scriptRef.fileName) { linkedSetOf() }.add(app.key)
                }
            }
            result.mapValues { (_, keys) -> keys.toSet() }
        }
    }

    /** Detaches [script] from all persisted Lite-Apps (including `DEFAULT`) inside one transaction. */
    suspend fun removeUserScriptFromAllLiteApps(script: UserScriptRef) = withContext(ioDispatcher) {
        database.transaction {
            for (app in liteAppQueries.getAllLiteApps().executeAsList()) {
                liteAppQueries.removeUserScriptFromLiteApp(
                    liteAppKey = app.key,
                    userScriptFile = script,
                )
            }
            liteAppQueries.removeUserScriptFromLiteApp(
                liteAppKey = DEFAULT_LITE_APP_KEY,
                userScriptFile = script,
            )
        }
    }

    /** Returns an export snapshot for non-`DEFAULT` Lite-App [key], or `null` if reserved or absent. */
    suspend fun getLiteAppExportBundle(key: String): LiteAppExportBundle? = withContext(ioDispatcher) {
        if (key.isBlank() || key.equals(DEFAULT_LITE_APP_KEY, ignoreCase = true)) {
            return@withContext null
        }
        database.transactionWithResult {
            val app = liteAppQueries.findLiteAppByKey(key).executeAsOneOrNull()?.toDomain()
                ?: return@transactionWithResult null
            buildExportBundleLocked(app)
        }
    }

    /** Returns export snapshots for all persisted non-`DEFAULT` Lite-Apps. */
    suspend fun getAllLiteAppExportBundles(): List<LiteAppExportBundle> = withContext(ioDispatcher) {
        database.transactionWithResult {
            liteAppQueries.getAllLiteApps().executeAsList().map { row ->
                buildExportBundleLocked(row.toDomain())
            }
        }
    }

    /**
     * Atomically restores [bundle] into `litebox.db`, returning `false` if [bundle]'s key already exists
     * and [overwriteExisting] is `false`, or `true` when created/overwritten.
     *
     * Rejects reserved `DEFAULT` or invalid storage keys with [IllegalArgumentException].
     */
    suspend fun restoreLiteAppBundle(
        bundle: LiteAppRestoreBundle,
        overwriteExisting: Boolean,
    ): Boolean {
        val key = bundle.liteApp.key
        require(LiteAppValidators.isValidStorageKey(key)) {
            "Invalid Lite-App storage key for restore: '$key'"
        }
        return withContext(ioDispatcher) {
            database.transactionWithResult {
                val existing = liteAppQueries.findLiteAppByKey(key).executeAsOneOrNull()
                if (existing != null && !overwriteExisting) {
                    return@transactionWithResult false
                }

                val resolvedDisplayOrder = if (existing != null) {
                    bundle.liteApp.displayOrder ?: existing.displayOrder
                } else {
                    bundle.liteApp.displayOrder ?: nextDisplayOrderLocked()
                }

                liteAppQueries.upsertLiteApp(
                    key = key,
                    name = bundle.liteApp.name,
                    startUrl = bundle.liteApp.startUrl,
                    sandbox = bundle.liteApp.sandbox,
                    themeColorHex = bundle.liteApp.themeColorHex,
                    displayOrder = resolvedDisplayOrder,
                    priority = bundle.liteApp.priority,
                    settings = bundle.liteApp.settings,
                    permissions = bundle.liteApp.permissions,
                )

                if (existing != null) {
                    clearLiteAppChildrenLocked(key)
                }

                for (endpoint in bundle.endpoints) {
                    liteAppQueries.insertEndpoint(
                        liteAppKey = key,
                        role = endpoint.role,
                        url = endpoint.url,
                        enabled = if (endpoint.enabled) 1L else 0L,
                        name = endpoint.name,
                        selector = endpoint.selector,
                        displayOrder = endpoint.displayOrder,
                    )
                }

                attachRestoredTagsLocked(liteAppKey = key, rawTagNames = bundle.tagNames)

                for (scriptRef in bundle.userScripts) {
                    if (scriptRef.fileName.isNotBlank()) {
                        liteAppQueries.addUserScriptToLiteApp(liteAppKey = key, userScriptFile = scriptRef)
                    }
                }

                true
            }
        }
    }

    private fun buildExportBundleLocked(app: LiteApp): LiteAppExportBundle = LiteAppExportBundle(
        liteApp = app,
        endpoints = liteAppQueries.getAllEndpointsForLiteApp(app.key).executeAsList().map { it.toDomain() },
        tagNames = liteAppQueries.getTagNamesForLiteApp(app.key).executeAsList(),
        userScripts = liteAppQueries.getUserScriptsForLiteApp(app.key).executeAsList(),
    )

    private fun nextDisplayOrderLocked(): Long {
        val maxExisting = liteAppQueries.getAllLiteApps()
            .executeAsList()
            .mapNotNull { it.displayOrder }
            .maxOrNull()
        return (maxExisting ?: -1L) + 1L
    }

    private fun clearLiteAppChildrenLocked(liteAppKey: String) {
        for (endpoint in liteAppQueries.getAllEndpointsForLiteApp(liteAppKey).executeAsList()) {
            liteAppQueries.deleteEndpointById(endpoint._id)
        }
        for (tag in liteAppQueries.getAllTags().executeAsList()) {
            liteAppQueries.removeTagFromLiteApp(liteAppKey = liteAppKey, tagId = tag._id)
        }
        for (scriptRef in liteAppQueries.getUserScriptsForLiteApp(liteAppKey).executeAsList()) {
            liteAppQueries.removeUserScriptFromLiteApp(liteAppKey = liteAppKey, userScriptFile = scriptRef)
        }
    }

    private fun attachRestoredTagsLocked(
        liteAppKey: String,
        rawTagNames: List<String>,
    ) {
        val knownTags = liteAppQueries.getAllTags().executeAsList().toMutableList()
        var nextTagOrder = (knownTags.mapNotNull { it.displayOrder }.maxOrNull() ?: -1L) + 1L

        for (rawName in rawTagNames) {
            val trimmedName = rawName.trim()
            if (trimmedName.isEmpty()) continue

            val existingTag = knownTags.firstOrNull {
                it.name.trim().equals(trimmedName, ignoreCase = true)
            }
            val tagId = if (existingTag != null) {
                existingTag._id
            } else {
                liteAppQueries.insertTag(name = trimmedName, displayOrder = nextTagOrder)
                nextTagOrder += 1L
                val refreshed = liteAppQueries.getAllTags().executeAsList()
                knownTags.clear()
                knownTags.addAll(refreshed)
                refreshed.firstOrNull { it.name.trim().equals(trimmedName, ignoreCase = true) }?._id
                    ?: continue
            }
            liteAppQueries.addTagToLiteApp(liteAppKey = liteAppKey, tagId = tagId)
        }
    }

    /** Stores or overwrites a one-shot [PendingUrlAction] keyed by [PendingUrlAction.liteAppKey]. */
    suspend fun putPendingUrl(action: PendingUrlAction) = withContext(ioDispatcher) {
        pendingUrlQueries.upsert(
            liteAppKey = action.liteAppKey,
            url = action.url,
            navigateToSettings = if (action.navigateToSettings) 1L else 0L,
        )
    }

    /** Atomically reads and deletes any pending URL action for [liteAppKey] inside one transaction. */
    suspend fun consumePendingUrl(liteAppKey: String): PendingUrlAction? = withContext(ioDispatcher) {
        database.transactionWithResult {
            val row = pendingUrlQueries.getByKey(liteAppKey).executeAsOneOrNull()
                ?: return@transactionWithResult null
            pendingUrlQueries.deleteByKey(liteAppKey)
            PendingUrlAction(
                liteAppKey = row.liteAppKey,
                url = row.url,
                navigateToSettings = row.navigateToSettings == 1L,
            )
        }
    }

    /** Returns persisted metadata records for customized isolation sandboxes. */
    suspend fun getSandboxMetadata(): List<SandboxMetadata> = withContext(ioDispatcher) {
        sandboxMetadataQueries.getAll().executeAsList().map { it.toDomain() }
    }

    /** Inserts or updates [metadata] for a sandbox isolation profile. */
    suspend fun upsertSandboxMetadata(metadata: SandboxMetadata) = withContext(ioDispatcher) {
        sandboxMetadataQueries.upsert(
            sandboxName = metadata.sandbox.suffix,
            label = metadata.label,
            enabled = if (metadata.enabled) 1L else 0L,
        )
    }

    /** Updates the display [label] for [sandbox], inserting an enabled row if absent. */
    suspend fun updateSandboxLabel(sandbox: Sandbox, label: String?) = withContext(ioDispatcher) {
        sandboxMetadataQueries.upsertLabel(
            sandboxName = sandbox.suffix,
            label = label,
        )
    }

    /** Updates whether [sandbox] is enabled while preserving any existing custom label. */
    suspend fun setSandboxEnabled(sandbox: Sandbox, enabled: Boolean) = withContext(ioDispatcher) {
        database.transaction {
            val existing = sandboxMetadataQueries.getByName(sandbox.suffix).executeAsOneOrNull()
            sandboxMetadataQueries.upsert(
                sandboxName = sandbox.suffix,
                label = existing?.label,
                enabled = if (enabled) 1L else 0L,
            )
        }
    }

    /** Rebuilds and compacts `litebox.db` via `VACUUM` outside any transaction. */
    suspend fun vacuum() = withContext(ioDispatcher) {
        driver.execute(null, "VACUUM", 0)
        Unit
    }
}

private fun DbLiteApp.toDomain(): LiteApp = LiteApp(
    id = _id,
    key = key,
    name = name,
    startUrl = startUrl,
    sandbox = sandbox,
    themeColorHex = themeColorHex,
    displayOrder = displayOrder,
    priority = priority,
    settings = settings ?: CoreWebViewSettings(),
    permissions = permissions ?: Permissions(),
)

private fun LiteAppSubset.toSummary(): LiteAppSummary = LiteAppSummary(
    key = key,
    name = name,
    startUrl = startUrl,
    sandbox = sandbox,
    displayOrder = displayOrder,
)

private fun DbEndpoint.toDomain(): Endpoint = Endpoint(
    id = _id,
    liteAppKey = liteAppKey,
    role = role,
    url = url,
    enabled = (enabled ?: 1L) != 0L,
    name = name,
    selector = selector,
    displayOrder = displayOrder,
)

private fun DbTag.toDomain(): Tag = Tag(
    id = _id,
    name = name,
    displayOrder = displayOrder,
)

private fun DbSandboxMetadata.toDomain(): SandboxMetadata = SandboxMetadata(
    sandbox = Sandbox.fromProcessSuffix(sandboxName),
    label = label,
    enabled = (enabled ?: 1L) != 0L,
)
