package com.paos.camera.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.paos.camera.R
import com.paos.camera.model.CameraDeviceReport
import com.paos.camera.model.CameraUnitReport
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.CameraReportExporter
import com.paos.locale.paosChange
import com.paos.locale.paosPress

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraDiagnosticsScreen(
    report: CameraDeviceReport?,
    analysis: com.paos.camera.ai.AiAnalysisState? = null,
    recentTimings: List<com.paos.camera.ai.AiAnalysisTimings> = emptyList(),
    onBack: () -> Unit,
    onRescan: () -> Unit,
    onOpenLanguagePicker: () -> Unit
) {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.diag_copied_toast)
    val shareChooserTitle = stringResource(R.string.diag_share_chooser_title)
    val exportFailedTemplate = stringResource(R.string.diag_export_failed, "%s")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.camera_diagnostics_title),
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.paosPress().testTag("btn_diag_back")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRescan,
                        modifier = Modifier.paosPress().testTag("btn_diag_rescan")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.action_rescan)
                        )
                    }
                    IconButton(
                        onClick = onOpenLanguagePicker,
                        modifier = Modifier.paosPress().testTag("btn_diag_language")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = stringResource(R.string.action_language)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .testTag("screen_diagnostics"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            if (report == null) {
                item {
                    Text(
                        text = stringResource(R.string.status_scanning_cameras),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                if (recentTimings.isNotEmpty()) item {
                    fun stats(values: List<Long>) = com.paos.camera.ai.LatencyPercentiles.compute(values).run {
                        "$p50Ms / $p90Ms / $maxMs ms"
                    }
                    Text("AI · n=${recentTimings.size} · P50 / P90 / MAX\n" +
                        "E2E  " + stats(recentTimings.map { it.totalEndToEndMs }) +
                        "\nHTTP  " + stats(recentTimings.map { it.uploadAndNetworkMs + it.cloudResponseMs }) +
                        "\nLocal  " + stats(recentTimings.map { it.totalEndToEndMs - it.uploadAndNetworkMs - it.cloudResponseMs }))
                }
                analysis?.timings?.let { times ->
                    item {
                        Text("AI ${analysis.uploadedDimensions.orEmpty()} · ${analysis.uploadedByteCount ?: 0} B\n" +
                            times.compactSummary() + "\n" + analysis.lastApplicationResult?.appliedChanges.orEmpty().joinToString() +
                            "\n" + analysis.lastApplicationResult?.unsupportedSkipped.orEmpty().joinToString(),
                            modifier = Modifier.testTag("text_ai_timings"))
                    }
                }
                // 1. Device info card
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("card_diag_device"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.diag_device_section),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_device_model,
                                    report.device.model,
                                    report.device.manufacturer,
                                    report.device.brand
                                ),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_device_product,
                                    report.device.device,
                                    report.device.product
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_device_os,
                                    report.device.androidRelease,
                                    report.device.sdkInt
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_device_build,
                                    report.device.buildDisplay,
                                    report.device.buildIncremental
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.diag_privacy_notice),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // 2. Scan summary & JSON export actions
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("card_diag_summary")
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.diag_summary_section),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_accessible_cameras,
                                    report.accessibleCameraCount,
                                    report.defaultCameraId ?: "-"
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.paosChange(report.generatedAtIso).testTag("text_diag_camera_count")
                            )
                            if (report.scanErrors.isNotEmpty()) {
                                report.scanErrors.forEach { err ->
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            CameraReportExporter.copyReportToClipboard(context, report)
                                        }.onSuccess {
                                            Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            Toast.makeText(
                                                context,
                                                String.format(exportFailedTemplate, err.message ?: "error"),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .paosPress()
                                        .testTag("btn_copy_report_json")
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.diag_copy_json))
                                }

                                Button(
                                    onClick = {
                                        runCatching {
                                            val intent = CameraReportExporter.createShareIntent(
                                                context = context,
                                                report = report,
                                                chooserTitle = shareChooserTitle
                                            )
                                            context.startActivity(intent)
                                        }.onFailure { err ->
                                            Toast.makeText(
                                                context,
                                                String.format(exportFailedTemplate, err.message ?: "error"),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .paosPress()
                                        .testTag("btn_share_report_json")
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.diag_share_json))
                                }
                            }
                        }
                    }
                }

                // 3. Per-camera cards
                if (report.cameras.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.diag_no_cameras_in_report),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else {
                    items(report.cameras, key = { it.cameraId }) { cam ->
                        CameraCapabilityCard(cam)
                    }
                }
            }

            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CameraCapabilityCard(cam: CameraUnitReport) {
    val yes = stringResource(R.string.diag_yes)
    val no = stringResource(R.string.diag_no)
    val roleLabel = lensRoleLabel(cam.lens?.inferredRole)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("card_diag_camera_${cam.cameraId}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.diag_camera_card_title, cam.cameraId, roleLabel),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            if (!cam.queryError.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.diag_query_error, cam.queryError),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
                return@Column
            }

            Text(
                text = stringResource(R.string.diag_hardware_level, cam.hardwareLevel),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(
                    R.string.diag_facing_orientation,
                    cam.lensFacing,
                    cam.sensorOrientation,
                    if (cam.flashAvailable) yes else no
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(
                    R.string.diag_sensor_array,
                    cam.pixelArraySize?.label() ?: "-",
                    cam.activeArraySize?.label() ?: "-"
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = if (cam.isLogicalMultiCamera) {
                    stringResource(
                        R.string.diag_logical_camera,
                        cam.physicalCameraIds.joinToString(", ").ifBlank { "-" }
                    )
                } else {
                    stringResource(R.string.diag_single_camera)
                },
                style = MaterialTheme.typography.bodySmall
            )

            // 4 core manual capability status badges
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CapabilityBadge(
                    label = stringResource(R.string.diag_cap_manual_shutter),
                    supported = cam.exposure?.supportsManualShutter == true
                )
                CapabilityBadge(
                    label = stringResource(R.string.diag_cap_manual_iso),
                    supported = cam.exposure?.supportsManualIso == true
                )
                CapabilityBadge(
                    label = stringResource(R.string.diag_cap_manual_focus),
                    supported = cam.focus?.supportsManualFocus == true
                )
                CapabilityBadge(
                    label = stringResource(R.string.diag_cap_manual_wb),
                    supported = cam.whiteBalance?.supportsManualWhiteBalanceParameters == true
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // Exposure & ISO
            cam.exposure?.let { exp ->
                SectionHeading(stringResource(R.string.diag_exposure_section))
                val shutterStr = exp.exposureTimeRangeNs?.let {
                    "${CameraCapabilityEvaluator.formatExposureDuration(it.min)} – ${CameraCapabilityEvaluator.formatExposureDuration(it.max)}"
                } ?: "-"
                val isoStr = exp.isoSensitivityRange?.let { "${it.min} – ${it.max}" } ?: "-"
                val evStr = exp.aeCompensationRange?.let {
                    "${it.min}..${it.max} (step ${exp.aeCompensationStep?.label() ?: "-"})"
                } ?: "-"
                Text(stringResource(R.string.diag_shutter_range, shutterStr), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.diag_iso_range, isoStr), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.diag_ae_modes, exp.aeAvailableModes.joinToString(", ").ifBlank { "-" }, evStr),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // Focus
            cam.focus?.let { foc ->
                SectionHeading(stringResource(R.string.diag_focus_section))
                Text(
                    stringResource(R.string.diag_focus_modes, foc.afAvailableModes.joinToString(", ").ifBlank { "-" }),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.diag_focus_distance,
                        foc.minimumFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "-",
                        foc.hyperfocalDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "-",
                        if (foc.supportsVariableFocusDistance) yes else no
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // White Balance
            cam.whiteBalance?.let { wb ->
                SectionHeading(stringResource(R.string.diag_wb_section))
                Text(
                    stringResource(
                        R.string.diag_wb_modes,
                        wb.awbAvailableModes.joinToString(", ").ifBlank { "-" },
                        if (wb.supportsAwbOff) yes else no,
                        if (wb.hasManualPostProcessingCapability) yes else no
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // Lens optics
            cam.lens?.let { lens ->
                SectionHeading(stringResource(R.string.diag_lens_section))
                val focals = lens.focalLengthsMm.joinToString(", ") { "${it}mm" }.ifBlank { "-" }
                val apertures = lens.apertures.joinToString(", ") { "f/$it" }.ifBlank { "-" }
                val ois = lens.opticalStabilizationModes.joinToString(", ").ifBlank { "-" }
                Text(
                    stringResource(R.string.diag_lens_optics, focals, apertures, ois),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // Image outputs
            cam.outputs?.let { out ->
                SectionHeading(stringResource(R.string.diag_outputs_section))
                Text(
                    stringResource(
                        R.string.diag_jpeg_summary,
                        out.jpegSizes.size,
                        out.jpegSizes.firstOrNull()?.label() ?: "-",
                        out.recommendedStandardJpegSize?.label() ?: "-"
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.diag_yuv_summary,
                        out.yuv420888Sizes.size,
                        out.yuv420888Sizes.firstOrNull()?.label() ?: "-"
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.diag_highres_summary,
                        out.highResolutionJpegSizes.size,
                        out.highResolutionJpegSizes.firstOrNull()?.label() ?: "-"
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.diag_preview_summary,
                        out.recommendedPreviewSize?.label() ?: "-",
                        if (out.previewAndJpegCompatible) yes else no
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            cam.keys?.let { keys ->
                Text(
                    stringResource(
                        R.string.diag_keys_summary,
                        keys.requestKeyCount,
                        keys.resultKeyCount,
                        keys.characteristicsKeyCount
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Physical sub-cameras (for logical multi-camera)
            if (cam.physicalCameras.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                SectionHeading(stringResource(R.string.diag_physical_section, cam.physicalCameras.size))
                cam.physicalCameras.forEach { phys ->
                    if (!phys.queryError.isNullOrBlank()) {
                        Text(
                            text = "Physical ID ${phys.physicalCameraId}: ${phys.queryError}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        val fStr = phys.focalLengthsMm.joinToString(",") { "${it}mm" }.ifBlank { "-" }
                        val aStr = phys.apertures.joinToString(",") { "f/$it" }.ifBlank { "-" }
                        Text(
                            text = stringResource(
                                R.string.diag_physical_line,
                                phys.physicalCameraId,
                                fStr,
                                aStr,
                                if (phys.supportsManualShutter) yes else no,
                                if (phys.supportsManualIso) yes else no,
                                if (phys.supportsManualFocus) yes else no,
                                if (phys.supportsManualWhiteBalanceParameters) yes else no
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Limitations
            if (cam.limitations.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                SectionHeading(stringResource(R.string.diag_limitations_section))
                cam.limitations.forEach { lim ->
                    Text(
                        text = "• $lim",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun CapabilityBadge(label: String, supported: Boolean) {
    val bg = if (supported) Color(0xFF1B5E20) else Color(0xFF4E342E)
    val statusText = if (supported) {
        stringResource(R.string.diag_supported)
    } else {
        stringResource(R.string.diag_unsupported)
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(8.dp)
    ) {
        Text(
            text = "$label: $statusText",
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}
