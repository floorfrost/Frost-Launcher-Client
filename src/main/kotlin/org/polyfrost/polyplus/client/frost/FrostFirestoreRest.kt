package org.polyfrost.polyplus.client.frost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.utils.runSuspendCatching
import org.polyfrost.polyplus.libs.ktor.client.request.delete
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.request.header
import org.polyfrost.polyplus.libs.ktor.client.request.parameter
import org.polyfrost.polyplus.libs.ktor.client.request.post
import org.polyfrost.polyplus.libs.ktor.client.request.request
import org.polyfrost.polyplus.libs.ktor.client.request.setBody
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.ContentType
import org.polyfrost.polyplus.libs.ktor.http.HttpHeaders
import org.polyfrost.polyplus.libs.ktor.http.HttpMethod
import org.polyfrost.polyplus.libs.ktor.http.contentType
import org.polyfrost.polyplus.libs.ktor.http.isSuccess

internal data class FirestoreDocument(
    val id: String,
    val fields: JsonObject,
)

/**
 * Shared Cloud Firestore v1 REST client + typed value codec used across FrostAuthService and FrostSocialService.
 */
internal object FrostFirestoreRest {

    fun fsString(value: String): JsonObject = buildJsonObject {
        put("stringValue", value)
    }

    fun fsBool(value: Boolean): JsonObject = buildJsonObject {
        put("booleanValue", value)
    }

    fun fsLong(value: Long): JsonObject = buildJsonObject {
        put("integerValue", value.toString())
    }

    fun fsArray(values: List<JsonObject>): JsonObject = buildJsonObject {
        put("arrayValue", buildJsonObject {
            put("values", JsonArray(values))
        })
    }

    fun fsMap(fields: Map<String, JsonElement>): JsonObject = buildJsonObject {
        put("mapValue", buildJsonObject {
            put("fields", JsonObject(fields))
        })
    }

    fun toFsValue(element: JsonElement): JsonObject = when (element) {
        JsonNull -> buildJsonObject { put("nullValue", JsonNull) }
        is JsonObject -> fsMap(element.entries.associate { (k, v) -> k to toFsValue(v) })
        is JsonArray -> fsArray(element.map(::toFsValue))
        is JsonPrimitive -> {
            val bool = element.booleanOrNull
            val longVal = element.longOrNull
            val doubleVal = element.doubleOrNull
            when {
                element.isString -> fsString(element.content)
                bool != null -> fsBool(bool)
                longVal != null -> fsLong(longVal)
                doubleVal != null -> buildJsonObject { put("doubleValue", doubleVal) }
                else -> fsString(element.content)
            }
        }
    }

    fun str(fields: JsonObject?, key: String): String? =
        (fields?.get(key) as? JsonObject)?.get("stringValue")?.jsonPrimitive?.content

    fun bool(fields: JsonObject?, key: String): Boolean? =
        (fields?.get(key) as? JsonObject)?.get("booleanValue")?.jsonPrimitive?.booleanOrNull

    fun long(fields: JsonObject?, key: String): Long? {
        val obj = fields?.get(key) as? JsonObject ?: return null
        return obj["integerValue"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: obj["integerValue"]?.jsonPrimitive?.longOrNull
            ?: obj["doubleValue"]?.jsonPrimitive?.doubleOrNull?.toLong()
    }

    fun mapFields(fields: JsonObject?, key: String): JsonObject? =
        ((fields?.get(key) as? JsonObject)?.get("mapValue") as? JsonObject)?.get("fields") as? JsonObject

    fun stringArray(fields: JsonObject?, key: String): List<String> {
        val arr = ((fields?.get(key) as? JsonObject)?.get("arrayValue") as? JsonObject)?.get("values") as? JsonArray
            ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.get("stringValue")?.jsonPrimitive?.content }
    }

    fun stringMembers(fields: JsonObject?, key: String): List<String> {
        val asArray = stringArray(fields, key)
        if (asArray.isNotEmpty()) return asArray
        val asMap = mapFields(fields, key) ?: return emptyList()
        return asMap.entries.mapNotNull { (uid, el) ->
            val active = (el as? JsonObject)?.get("booleanValue")?.jsonPrimitive?.booleanOrNull ?: true
            if (active) uid else null
        }
    }

    fun docIdFromName(name: String?): String =
        name?.substringAfterLast('/')?.trim().orEmpty()

    suspend fun getDoc(docPath: String, token: String): FirestoreDocument? {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/$docPath") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val obj = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        }.getOrNull() ?: return null
        val id = docIdFromName(obj["name"]?.jsonPrimitive?.content).ifEmpty { docIdFromName(docPath) }
        val fields = obj["fields"] as? JsonObject ?: JsonObject(emptyMap())
        return FirestoreDocument(id, fields)
    }

    suspend fun patchDoc(
        docPath: String,
        fields: JsonObject,
        mask: List<String>?,
        token: String,
    ): Boolean {
        val resp = runSuspendCatching {
            val body = buildJsonObject { put("fields", fields) }.toString()
            PolyPlusClient.HTTP.request("${FrostFirebaseConfig.FIRESTORE_BASE}/$docPath") {
                method = HttpMethod.Patch
                header(HttpHeaders.Authorization, "Bearer $token")
                mask?.forEach { parameter("updateMask.fieldPaths", it) }
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrNull()
        return resp?.status?.isSuccess() == true
    }

    suspend fun createDoc(
        collectionPath: String,
        fields: JsonObject,
        token: String,
        documentId: String? = null,
    ): FirestoreDocument? {
        val resp = runSuspendCatching {
            val body = buildJsonObject { put("fields", fields) }.toString()
            PolyPlusClient.HTTP.post("${FrostFirebaseConfig.FIRESTORE_BASE}/$collectionPath") {
                header(HttpHeaders.Authorization, "Bearer $token")
                documentId?.let { parameter("documentId", it) }
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val obj = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        }.getOrNull() ?: return null
        val id = docIdFromName(obj["name"]?.jsonPrimitive?.content)
        val savedFields = obj["fields"] as? JsonObject ?: fields
        return FirestoreDocument(id, savedFields)
    }

    suspend fun deleteDoc(docPath: String, token: String): Boolean {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.FIRESTORE_BASE}/$docPath") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull()
        return resp?.status?.isSuccess() == true
    }

    suspend fun listDocs(collectionPath: String, pageSize: Int, token: String, maxPages: Int = 5): Result<List<FirestoreDocument>> {
        val docs = mutableListOf<FirestoreDocument>()
        var pageToken: String? = null
        for (page in 0 until maxPages) {
            val resp = runSuspendCatching {
                PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/$collectionPath") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    parameter("pageSize", pageSize)
                    pageToken?.let { parameter("pageToken", it) }
                }
            }.getOrElse { return Result.failure(it) }
            if (!resp.status.isSuccess()) {
                return Result.failure(IllegalStateException("Firestore list $collectionPath returned ${resp.status}"))
            }
            val obj = runCatching {
                FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
            }.getOrElse { return Result.failure(it) }
            val arr = obj["documents"] as? JsonArray
            arr?.forEach { el ->
                val docObj = el as? JsonObject ?: return@forEach
                val id = docIdFromName(docObj["name"]?.jsonPrimitive?.content)
                if (id.isNotEmpty()) {
                    docs += FirestoreDocument(id, docObj["fields"] as? JsonObject ?: JsonObject(emptyMap()))
                }
            }
            pageToken = obj["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (pageToken == null) break
        }
        return Result.success(docs)
    }

    suspend fun runQuery(
        collectionId: String,
        token: String,
        parentDocPath: String? = null,
        fieldPath: String? = null,
        op: String? = null,
        filterValue: JsonObject? = null,
        orderByField: String? = null,
        descending: Boolean = false,
        limit: Int? = null,
    ): Result<List<FirestoreDocument>> {
        val queryObj = buildJsonObject {
            put("from", JsonArray(listOf(buildJsonObject { put("collectionId", collectionId) })))
            if (fieldPath != null && op != null && filterValue != null) {
                put("where", buildJsonObject {
                    put("fieldFilter", buildJsonObject {
                        put("field", buildJsonObject { put("fieldPath", fieldPath) })
                        put("op", op)
                        put("value", filterValue)
                    })
                })
            }
            if (orderByField != null) {
                put("orderBy", JsonArray(listOf(buildJsonObject {
                    put("field", buildJsonObject { put("fieldPath", orderByField) })
                    put("direction", if (descending) "DESCENDING" else "ASCENDING")
                })))
            }
            if (limit != null) {
                put("limit", limit)
            }
        }
        val body = buildJsonObject { put("structuredQuery", queryObj) }.toString()
        val endpoint = if (parentDocPath.isNullOrBlank()) {
            "${FrostFirebaseConfig.FIRESTORE_BASE}:runQuery"
        } else {
            "${FrostFirebaseConfig.FIRESTORE_BASE}/$parentDocPath:runQuery"
        }
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.post(endpoint) {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrElse { return Result.failure(it) }
        if (!resp.status.isSuccess()) {
            return Result.failure(IllegalStateException("Firestore query $collectionId returned ${resp.status}"))
        }
        val arr = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonArray.serializer(), resp.bodyAsText())
        }.getOrElse { return Result.failure(it) }
        val docs = arr.mapNotNull { el ->
            val docObj = (el as? JsonObject)?.get("document") as? JsonObject ?: return@mapNotNull null
            val id = docIdFromName(docObj["name"]?.jsonPrimitive?.content)
            if (id.isEmpty()) return@mapNotNull null
            FirestoreDocument(id, docObj["fields"] as? JsonObject ?: JsonObject(emptyMap()))
        }
        return Result.success(docs)
    }
}
