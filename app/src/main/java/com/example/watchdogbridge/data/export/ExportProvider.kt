package com.example.watchdogbridge.data.export

import android.content.Context
import android.os.RemoteException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

sealed class ExportWriteOutcome {
    data class Written(val hcRecordId: String?) : ExportWriteOutcome()
    data class Rejected(val error: String) : ExportWriteOutcome()
    data class Retry(val error: String) : ExportWriteOutcome()
    data class RateLimited(val error: String) : ExportWriteOutcome()
    data object PermissionMissing : ExportWriteOutcome()
}

sealed class ExportDeleteOutcome {
    data object Deleted : ExportDeleteOutcome()
    data class Rejected(val error: String) : ExportDeleteOutcome()
    data class Retry(val error: String) : ExportDeleteOutcome()
    data class RateLimited(val error: String) : ExportDeleteOutcome()
    data object PermissionMissing : ExportDeleteOutcome()
}

/** Health Connect nutrition writer boundary; tests use a fake. */
interface ExportProvider {
    suspend fun hasWritePermission(): Boolean
    suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome
    suspend fun delete(clientRecordId: String): ExportDeleteOutcome
}

/** Exact ContextKernel record mapping into Health Connect NutritionRecord. */
object ExportRecordMapper {
    fun mealTypeInt(value: String): Int = when (value.lowercase()) {
        "breakfast" -> MealType.MEAL_TYPE_BREAKFAST
        "lunch" -> MealType.MEAL_TYPE_LUNCH
        "dinner" -> MealType.MEAL_TYPE_DINNER
        "snack" -> MealType.MEAL_TYPE_SNACK
        else -> MealType.MEAL_TYPE_UNKNOWN
    }

    fun toNutritionRecord(spec: ExportRecordSpec, version: Long): NutritionRecord {
        val offset = ZoneOffset.of(spec.zoneOffset)
        val metadata = Metadata.manualEntry(spec.clientRecordId, version)
        return NutritionRecord(
            startTime = Instant.parse(spec.start),
            startZoneOffset = offset,
            endTime = Instant.parse(spec.end),
            endZoneOffset = offset,
            metadata = metadata,
            energy = Energy.kilocalories(spec.caloriesKcal),
            protein = spec.proteinG?.let { Mass.grams(it) },
            totalCarbohydrate = spec.carbsG?.let { Mass.grams(it) },
            totalFat = spec.fatG?.let { Mass.grams(it) },
            name = spec.name,
            mealType = mealTypeInt(spec.mealType),
        )
    }
}

object ExportErrorClassifier {
    private fun isRateLimit(error: Throwable): Boolean {
        val message = error.message?.lowercase() ?: return false
        return message.contains("quota") || message.contains("too many") || message.contains("rate limit")
    }

    /**
     * Safe typed errors only: class/status tags, never record contents or names.
     * IllegalArgumentException is record validation (permanent); connect-client
     * reports transient provider failures as IllegalStateException (data sync in
     * progress / internal / unknown), RemoteException (remote) or IOException.
     */
    fun writeFailure(error: Exception): ExportWriteOutcome = when {
        error is SecurityException -> ExportWriteOutcome.PermissionMissing
        isRateLimit(error) -> ExportWriteOutcome.RateLimited("provider_rate_limited")
        error is IllegalArgumentException -> ExportWriteOutcome.Rejected("provider_rejected:IllegalArgumentException")
        error is IOException -> ExportWriteOutcome.Retry("provider_network")
        error is RemoteException -> ExportWriteOutcome.Retry("provider_transient:RemoteException")
        error is IllegalStateException -> ExportWriteOutcome.Retry("provider_transient:IllegalStateException")
        else -> ExportWriteOutcome.Retry("provider_transient:${error.javaClass.simpleName}")
    }

    fun deleteFailure(error: Exception): ExportDeleteOutcome = when {
        error is SecurityException -> ExportDeleteOutcome.PermissionMissing
        isRateLimit(error) -> ExportDeleteOutcome.RateLimited("provider_rate_limited")
        error is IllegalArgumentException -> ExportDeleteOutcome.Rejected("provider_rejected:IllegalArgumentException")
        error is IOException -> ExportDeleteOutcome.Retry("provider_network")
        error is RemoteException -> ExportDeleteOutcome.Retry("provider_transient:RemoteException")
        error is IllegalStateException -> ExportDeleteOutcome.Retry("provider_transient:IllegalStateException")
        else -> ExportDeleteOutcome.Retry("provider_transient:${error.javaClass.simpleName}")
    }
}

/** Real Health Connect writer for the opt-in export pass (WRITE_NUTRITION only). */
class HealthConnectExportBackend(context: Context) : ExportProvider {
    private val appContext = context.applicationContext
    private val client by lazy { HealthConnectClient.getOrCreate(appContext) }

    override suspend fun hasWritePermission(): Boolean = try {
        EXPORT_WRITE_PERMISSION in client.permissionController.getGrantedPermissions()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    override suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome {
        val record = try {
            ExportRecordMapper.toNutritionRecord(spec, version)
        } catch (_: Exception) {
            return ExportWriteOutcome.Rejected("invalid_record")
        }
        return try {
            val response = client.insertRecords(listOf(record))
            val id = response.recordIdsList.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: return ExportWriteOutcome.Retry("provider_missing_record_id")
            ExportWriteOutcome.Written(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ExportErrorClassifier.writeFailure(error)
        }
    }

    override suspend fun delete(clientRecordId: String): ExportDeleteOutcome {
        return try {
            client.deleteRecords(
                NutritionRecord::class,
                recordIdsList = emptyList(),
                clientRecordIdsList = listOf(clientRecordId),
            )
            ExportDeleteOutcome.Deleted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ExportErrorClassifier.deleteFailure(error)
        }
    }
}
