package io.opendroid.app.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Unified 24dp rounded-stroke vector icon pack designed specifically for OpenDroid.
 * Every icon maps 1:1 to the exact operation it represents (no mismatched generic placeholders).
 */
object OpenDroidIcons {

    private fun icon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

    private fun ImageVector.Builder.stroke(
        width: Float = 1.9f,
        block: PathBuilder.() -> Unit,
    ) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }

    private fun ImageVector.Builder.fill(
        block: PathBuilder.() -> Unit,
    ) {
        path(
            fill = SolidColor(Color.Black),
            pathFillType = PathFillType.NonZero,
            pathBuilder = block,
        )
    }

    // --- Bottom Navigation ---

    /** Layered virtual phone inside host frame -> Virtual Machines */
    val VmStack: ImageVector by lazy {
        icon("VmStack") {
            stroke {
                // Foreground virtual device
                moveTo(5f, 7.5f)
                arcTo(2f, 2f, 0f, false, true, 7f, 5.5f)
                horizontalLineTo(14f)
                arcTo(2f, 2f, 0f, false, true, 16f, 7.5f)
                verticalLineTo(19.5f)
                arcTo(2f, 2f, 0f, false, true, 14f, 21.5f)
                horizontalLineTo(7f)
                arcTo(2f, 2f, 0f, false, true, 5f, 19.5f)
                close()
                // Gesture bar inside device
                moveTo(9.2f, 18.4f)
                horizontalLineTo(11.8f)
                // Offset background instance silhouette
                moveTo(9f, 5.5f)
                verticalLineTo(4.5f)
                arcTo(2f, 2f, 0f, false, true, 11f, 2.5f)
                horizontalLineTo(17f)
                arcTo(2f, 2f, 0f, false, true, 19f, 4.5f)
                verticalLineTo(16f)
                arcTo(2f, 2f, 0f, false, true, 17f, 18f)
                horizontalLineTo(16f)
            }
        }
    }

    /** Layered archive vault -> ROM / GApps / APK Resource Library */
    val ResourceLibrary: ImageVector by lazy {
        icon("ResourceLibrary") {
            stroke {
                // Top lid
                moveTo(3f, 5.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 4.5f, 4f)
                horizontalLineTo(19.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 21f, 5.5f)
                verticalLineTo(7.5f)
                arcTo(1f, 1f, 0f, false, true, 20f, 8.5f)
                horizontalLineTo(4f)
                arcTo(1f, 1f, 0f, false, true, 3f, 7.5f)
                close()
                // Vault body
                moveTo(4.5f, 8.5f)
                verticalLineTo(18f)
                arcTo(2f, 2f, 0f, false, false, 6.5f, 20f)
                horizontalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, false, 19.5f, 18f)
                verticalLineTo(8.5f)
                // Drawer handle
                moveTo(9.8f, 12.8f)
                horizontalLineTo(14.2f)
            }
        }
    }

    /** Clean info circle -> About & Host Diagnostics */
    val HostInfo: ImageVector by lazy {
        icon("HostInfo") {
            stroke {
                moveTo(21f, 12f)
                arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                arcTo(9f, 9f, 0f, true, true, 21f, 12f)
                moveTo(12f, 11.2f)
                verticalLineTo(16.2f)
            }
            fill {
                moveTo(13.1f, 8.1f)
                arcTo(1.1f, 1.1f, 0f, true, true, 10.9f, 8.1f)
                arcTo(1.1f, 1.1f, 0f, true, true, 13.1f, 8.1f)
            }
        }
    }

    // --- Navigation & Core Actions ---

    val Plus: ImageVector by lazy {
        icon("Plus") {
            stroke(2.1f) {
                moveTo(12f, 5f)
                verticalLineTo(19f)
                moveTo(5f, 12f)
                horizontalLineTo(19f)
            }
        }
    }

    val CloseX: ImageVector by lazy {
        icon("CloseX") {
            stroke(2f) {
                moveTo(6.5f, 6.5f)
                lineTo(17.5f, 17.5f)
                moveTo(17.5f, 6.5f)
                lineTo(6.5f, 17.5f)
            }
        }
    }

    val ArrowBack: ImageVector by lazy {
        icon("ArrowBack") {
            stroke(2f) {
                moveTo(19f, 12f)
                horizontalLineTo(5.5f)
                moveTo(11.5f, 6f)
                lineTo(5.5f, 12f)
                lineTo(11.5f, 18f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        icon("ChevronRight") {
            stroke(2f) {
                moveTo(9.5f, 6.5f)
                lineTo(15f, 12f)
                lineTo(9.5f, 17.5f)
            }
        }
    }

    /** Crisp checkmark used inside MD3 Expressive Switches & active indicators */
    val Check: ImageVector by lazy {
        icon("Check") {
            stroke(2.6f) {
                moveTo(5.2f, 12.6f)
                lineTo(9.8f, 17.2f)
                lineTo(18.8f, 7.6f)
            }
        }
    }

    /** Solid rounded play triangle -> Boot / Start stopped VM */
    val PowerStart: ImageVector by lazy {
        icon("PowerStart") {
            fill {
                moveTo(7.4f, 5.2f)
                curveTo(6.7f, 4.8f, 6f, 5.3f, 6f, 6.1f)
                verticalLineTo(17.9f)
                curveTo(6f, 18.7f, 6.7f, 19.2f, 7.4f, 18.8f)
                lineTo(18.2f, 12.9f)
                curveTo(18.9f, 12.5f, 18.9f, 11.5f, 18.2f, 11.1f)
                close()
            }
        }
    }

    /** Screen frame with entering arrow -> Enter running VM display (distinct from Start) */
    val EnterDisplay: ImageVector by lazy {
        icon("EnterDisplay") {
            stroke(2f) {
                // Display frame open on left for arrow
                moveTo(10.5f, 4.5f)
                horizontalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 19.5f, 6.5f)
                verticalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 17.5f, 19.5f)
                horizontalLineTo(10.5f)
                // Arrow entering screen
                moveTo(4f, 12f)
                horizontalLineTo(14.5f)
                moveTo(11f, 8.5f)
                lineTo(14.5f, 12f)
                lineTo(11f, 15.5f)
            }
        }
    }

    /** IEC Power symbol -> Stop / Shut down running VM */
    val PowerStop: ImageVector by lazy {
        icon("PowerStop") {
            stroke(2f) {
                moveTo(12f, 3.2f)
                verticalLineTo(11f)
                moveTo(17.4f, 6.8f)
                arcTo(7.4f, 7.4f, 0f, true, true, 6.6f, 6.8f)
            }
        }
    }

    /** Horizontal tuning sliders -> Manage VM settings */
    val TuneSliders: ImageVector by lazy {
        icon("TuneSliders") {
            stroke(1.9f) {
                // Top rail
                moveTo(4f, 6.5f)
                horizontalLineTo(7.5f)
                moveTo(11.5f, 6.5f)
                horizontalLineTo(20f)
                moveTo(11.5f, 6.5f)
                arcTo(2f, 2f, 0f, true, true, 7.5f, 6.5f)
                arcTo(2f, 2f, 0f, true, true, 11.5f, 6.5f)
                // Middle rail
                moveTo(4f, 12f)
                horizontalLineTo(12.5f)
                moveTo(16.5f, 12f)
                horizontalLineTo(20f)
                moveTo(16.5f, 12f)
                arcTo(2f, 2f, 0f, true, true, 12.5f, 12f)
                arcTo(2f, 2f, 0f, true, true, 16.5f, 12f)
                // Bottom rail
                moveTo(4f, 17.5f)
                horizontalLineTo(8.5f)
                moveTo(12.5f, 17.5f)
                horizontalLineTo(20f)
                moveTo(12.5f, 17.5f)
                arcTo(2f, 2f, 0f, true, true, 8.5f, 17.5f)
                arcTo(2f, 2f, 0f, true, true, 12.5f, 17.5f)
            }
        }
    }

    // --- System & Add-on Features ---

    /** Shield with Unix '#' superuser prompt -> Container Root (su) */
    val RootHash: ImageVector by lazy {
        icon("RootHash") {
            stroke(1.85f) {
                // Shield silhouette
                moveTo(12f, 2.8f)
                lineTo(19.5f, 5.6f)
                verticalLineTo(11.4f)
                curveTo(19.5f, 16.2f, 16.3f, 19.6f, 12f, 21.2f)
                curveTo(7.7f, 19.6f, 4.5f, 16.2f, 4.5f, 11.4f)
                verticalLineTo(5.6f)
                close()
                // '#' root prompt centered inside shield
                moveTo(10.6f, 8.4f)
                lineTo(9.8f, 15.2f)
                moveTo(14.2f, 8.4f)
                lineTo(13.4f, 15.2f)
                moveTo(8.4f, 10.6f)
                horizontalLineTo(15.6f)
                moveTo(8.1f, 13.2f)
                horizontalLineTo(15.3f)
            }
        }
    }

    /** Play prism triangle -> Google Services (Play Store & GMS) */
    val GooglePlay: ImageVector by lazy {
        icon("GooglePlay") {
            stroke(1.85f) {
                // Outer Play prism
                moveTo(5.4f, 3.8f)
                lineTo(19.2f, 11.2f)
                curveTo(19.9f, 11.6f, 19.9f, 12.4f, 19.2f, 12.8f)
                lineTo(5.4f, 20.2f)
                curveTo(4.7f, 20.6f, 4f, 20.1f, 4f, 19.3f)
                verticalLineTo(4.7f)
                curveTo(4f, 3.9f, 4.7f, 3.4f, 5.4f, 3.8f)
                close()
                // Internal Play facet diagonals
                moveTo(4.8f, 4.4f)
                lineTo(15.2f, 14.8f)
                moveTo(4.8f, 19.6f)
                lineTo(15.2f, 9.2f)
            }
        }
    }

    /** 3D isometric archive cube -> GApps ZIP Extension Package */
    val PackageZip: ImageVector by lazy {
        icon("PackageZip") {
            stroke(1.85f) {
                // Outer hexagon
                moveTo(12f, 2.8f)
                lineTo(19.8f, 7.2f)
                verticalLineTo(16.8f)
                lineTo(12f, 21.2f)
                lineTo(4.2f, 16.8f)
                verticalLineTo(7.2f)
                close()
                // Inner Y seam
                moveTo(4.2f, 7.2f)
                lineTo(12f, 11.6f)
                lineTo(19.8f, 7.2f)
                moveTo(12f, 11.6f)
                verticalLineTo(21.2f)
                // Package tape strap
                moveTo(8.1f, 5f)
                lineTo(15.9f, 9.4f)
            }
        }
    }

    /** Verification seal with check -> Google Device Certification (GSF ID) */
    val DeviceCertify: ImageVector by lazy {
        icon("DeviceCertify") {
            stroke(1.9f) {
                moveTo(21f, 12f)
                arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                arcTo(9f, 9f, 0f, true, true, 21f, 12f)
                moveTo(8.4f, 12.2f)
                lineTo(10.9f, 14.7f)
                lineTo(15.8f, 9.6f)
            }
        }
    }

    /** Phone silhouette with active live heartbeat pulse across dark screen -> Screen-Off Keep Alive */
    val ScreenOffKeepAlive: ImageVector by lazy {
        icon("ScreenOffKeepAlive") {
            stroke(1.85f) {
                // Smartphone outline
                moveTo(6f, 4.8f)
                arcTo(2.3f, 2.3f, 0f, false, true, 8.3f, 2.5f)
                horizontalLineTo(15.7f)
                arcTo(2.3f, 2.3f, 0f, false, true, 18f, 4.8f)
                verticalLineTo(19.2f)
                arcTo(2.3f, 2.3f, 0f, false, true, 15.7f, 21.5f)
                horizontalLineTo(8.3f)
                arcTo(2.3f, 2.3f, 0f, false, true, 6f, 19.2f)
                close()
                // Live pulse line running while display is dark
                moveTo(8.4f, 12f)
                horizontalLineTo(9.8f)
                lineTo(11f, 9.2f)
                lineTo(13f, 14.8f)
                lineTo(14.2f, 12f)
                horizontalLineTo(15.6f)
                // Top earpiece dot
                moveTo(11f, 5.5f)
                horizontalLineTo(13f)
            }
        }
    }

    /** Microchip with perimeter pins -> Device Profile & Hardware Identity */
    val DeviceIdentity: ImageVector by lazy {
        icon("DeviceIdentity") {
            stroke(1.85f) {
                // Outer package
                moveTo(7.5f, 6f)
                horizontalLineTo(16.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 18f, 7.5f)
                verticalLineTo(16.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 16.5f, 18f)
                horizontalLineTo(7.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6f, 16.5f)
                verticalLineTo(7.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 7.5f, 6f)
                close()
                // Core die
                moveTo(10f, 10f)
                horizontalLineTo(14f)
                verticalLineTo(14f)
                horizontalLineTo(10f)
                close()
                // Pins
                moveTo(9.5f, 3f)
                verticalLineTo(6f)
                moveTo(14.5f, 3f)
                verticalLineTo(6f)
                moveTo(9.5f, 18f)
                verticalLineTo(21f)
                moveTo(14.5f, 18f)
                verticalLineTo(21f)
                moveTo(3f, 9.5f)
                horizontalLineTo(6f)
                moveTo(3f, 14.5f)
                horizontalLineTo(6f)
                moveTo(18f, 9.5f)
                horizontalLineTo(21f)
                moveTo(18f, 14.5f)
                horizontalLineTo(21f)
            }
        }
    }

    // --- Apps & Installation ---

    /** Downward install arrow into tray -> Install local APK */
    val InstallApk: ImageVector by lazy {
        icon("InstallApk") {
            stroke(1.9f) {
                moveTo(12f, 3.8f)
                verticalLineTo(15f)
                moveTo(8f, 11.2f)
                lineTo(12f, 15.2f)
                lineTo(16f, 11.2f)
                moveTo(4.5f, 15.2f)
                verticalLineTo(18f)
                arcTo(2f, 2f, 0f, false, false, 6.5f, 20f)
                horizontalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, false, 19.5f, 18f)
                verticalLineTo(15.2f)
            }
        }
    }

    /** App tiles + down arrow -> Auto-install preset APKs on boot */
    val AutoInstallApps: ImageVector by lazy {
        icon("AutoInstallApps") {
            stroke(1.85f) {
                // Top-left app
                moveTo(4f, 5.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 5.2f, 4f)
                horizontalLineTo(8.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 10f, 5.2f)
                verticalLineTo(8.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 8.8f, 10f)
                horizontalLineTo(5.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 4f, 8.8f)
                close()
                // Top-right app
                moveTo(14f, 5.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 15.2f, 4f)
                horizontalLineTo(18.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 20f, 5.2f)
                verticalLineTo(8.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 18.8f, 10f)
                horizontalLineTo(15.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 14f, 8.8f)
                close()
                // Bottom-left app
                moveTo(4f, 15.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 5.2f, 14f)
                horizontalLineTo(8.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 10f, 15.2f)
                verticalLineTo(18.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 8.8f, 20f)
                horizontalLineTo(5.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 4f, 18.8f)
                close()
                // Bottom-right install arrow
                moveTo(17f, 13.5f)
                verticalLineTo(20f)
                moveTo(14.3f, 17.3f)
                lineTo(17f, 20f)
                lineTo(19.7f, 17.3f)
            }
        }
    }

    /** External launch arrow -> Launch installed guest app */
    val OpenApp: ImageVector by lazy {
        icon("OpenApp") {
            stroke(1.9f) {
                moveTo(18.5f, 13.5f)
                verticalLineTo(18f)
                arcTo(1.5f, 1.5f, 0f, false, true, 17f, 19.5f)
                horizontalLineTo(6f)
                arcTo(1.5f, 1.5f, 0f, false, true, 4.5f, 18f)
                verticalLineTo(7f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6f, 5.5f)
                horizontalLineTo(10.5f)
                moveTo(14.5f, 4.5f)
                horizontalLineTo(19.5f)
                verticalLineTo(9.5f)
                moveTo(10.5f, 13.5f)
                lineTo(19.5f, 4.5f)
            }
        }
    }

    // --- Hardware Pass-through Bridges ---

    /** GPS crosshair target -> Location / GNSS Bridge */
    val BridgeLocation: ImageVector by lazy {
        icon("BridgeLocation") {
            stroke(1.9f) {
                moveTo(18.5f, 12f)
                arcTo(6.5f, 6.5f, 0f, true, true, 5.5f, 12f)
                arcTo(6.5f, 6.5f, 0f, true, true, 18.5f, 12f)
                moveTo(12f, 2.8f)
                verticalLineTo(5.5f)
                moveTo(12f, 18.5f)
                verticalLineTo(21.2f)
                moveTo(2.8f, 12f)
                horizontalLineTo(5.5f)
                moveTo(18.5f, 12f)
                horizontalLineTo(21.2f)
            }
            fill {
                moveTo(13.8f, 12f)
                arcTo(1.8f, 1.8f, 0f, true, true, 10.2f, 12f)
                arcTo(1.8f, 1.8f, 0f, true, true, 13.8f, 12f)
            }
        }
    }

    /** Compass / motion orientation dial -> Sensors Bridge */
    val BridgeSensors: ImageVector by lazy {
        icon("BridgeSensors") {
            stroke(1.85f) {
                moveTo(20.8f, 12f)
                arcTo(8.8f, 8.8f, 0f, true, true, 3.2f, 12f)
                arcTo(8.8f, 8.8f, 0f, true, true, 20.8f, 12f)
                moveTo(15.6f, 8.4f)
                lineTo(13.5f, 13.5f)
                lineTo(8.4f, 15.6f)
                lineTo(10.5f, 10.5f)
                close()
            }
        }
    }

    /** Camera body + lens -> Camera2 Bridge */
    val BridgeCamera: ImageVector by lazy {
        icon("BridgeCamera") {
            stroke(1.85f) {
                moveTo(3.5f, 8.8f)
                arcTo(2f, 2f, 0f, false, true, 5.5f, 6.8f)
                horizontalLineTo(8f)
                lineTo(9.6f, 4.5f)
                horizontalLineTo(14.4f)
                lineTo(16f, 6.8f)
                horizontalLineTo(18.5f)
                arcTo(2f, 2f, 0f, false, true, 20.5f, 8.8f)
                verticalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 18.5f, 19.5f)
                horizontalLineTo(5.5f)
                arcTo(2f, 2f, 0f, false, true, 3.5f, 17.5f)
                close()
                moveTo(15.2f, 13f)
                arcTo(3.2f, 3.2f, 0f, true, true, 8.8f, 13f)
                arcTo(3.2f, 3.2f, 0f, true, true, 15.2f, 13f)
            }
        }
    }

    /** Capsule microphone + stand -> Microphone Bridge */
    val BridgeMic: ImageVector by lazy {
        icon("BridgeMic") {
            stroke(1.85f) {
                // Capsule
                moveTo(9f, 6f)
                arcTo(3f, 3f, 0f, false, true, 15f, 6f)
                verticalLineTo(11.5f)
                arcTo(3f, 3f, 0f, false, true, 9f, 11.5f)
                close()
                // Cradle arc
                moveTo(5.8f, 10.8f)
                verticalLineTo(11.5f)
                arcTo(6.2f, 6.2f, 0f, false, false, 18.2f, 11.5f)
                verticalLineTo(10.8f)
                // Stem & base
                moveTo(12f, 17.7f)
                verticalLineTo(21f)
                moveTo(8.5f, 21f)
                horizontalLineTo(15.5f)
            }
        }
    }

    /** Bidirectional pass-through arrows -> Hardware Bridge Dock Toggle */
    val HardwareBridge: ImageVector by lazy {
        icon("HardwareBridge") {
            stroke(1.9f) {
                moveTo(5f, 8.5f)
                horizontalLineTo(19f)
                moveTo(15.5f, 5f)
                lineTo(19f, 8.5f)
                lineTo(15.5f, 12f)
                moveTo(19f, 15.5f)
                horizontalLineTo(5f)
                moveTo(8.5f, 12f)
                lineTo(5f, 15.5f)
                lineTo(8.5f, 19f)
            }
        }
    }

    // --- Maintenance, Health & Diagnostics ---

    /** Circular clockwise arrow -> Restart VM */
    val RestartVm: ImageVector by lazy {
        icon("RestartVm") {
            stroke(1.9f) {
                moveTo(20f, 12f)
                arcTo(8f, 8f, 0f, true, true, 17.5f, 6.2f)
                moveTo(18f, 3.2f)
                verticalLineTo(7f)
                horizontalLineTo(14.2f)
            }
        }
    }

    /** Minimal bin -> Permanently delete VM */
    val TrashDelete: ImageVector by lazy {
        icon("TrashDelete") {
            stroke(1.85f) {
                moveTo(4f, 6.5f)
                horizontalLineTo(20f)
                moveTo(9.2f, 6.5f)
                verticalLineTo(4.6f)
                arcTo(1.1f, 1.1f, 0f, false, true, 10.3f, 3.5f)
                horizontalLineTo(13.7f)
                arcTo(1.1f, 1.1f, 0f, false, true, 14.8f, 4.6f)
                verticalLineTo(6.5f)
                moveTo(6.5f, 6.5f)
                lineTo(7.4f, 18.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 9.2f, 20.5f)
                horizontalLineTo(14.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 16.6f, 18.8f)
                lineTo(17.5f, 6.5f)
                moveTo(10.2f, 10.5f)
                verticalLineTo(16.2f)
                moveTo(13.8f, 10.5f)
                verticalLineTo(16.2f)
            }
        }
    }

    /** Heartbeat waveform -> Live Health Probe */
    val HealthPulse: ImageVector by lazy {
        icon("HealthPulse") {
            stroke(1.95f) {
                moveTo(3f, 12f)
                horizontalLineTo(6.8f)
                lineTo(9.4f, 5.5f)
                lineTo(13.6f, 18.5f)
                lineTo(16.2f, 12f)
                horizontalLineTo(21f)
            }
        }
    }

    /** Document with folded corner -> Sanitized Diagnostic Report */
    val DiagnosticDoc: ImageVector by lazy {
        icon("DiagnosticDoc") {
            stroke(1.85f) {
                moveTo(6.5f, 3.2f)
                horizontalLineTo(14f)
                lineTo(19f, 8.2f)
                verticalLineTo(19.3f)
                arcTo(1.5f, 1.5f, 0f, false, true, 17.5f, 20.8f)
                horizontalLineTo(6.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 5f, 19.3f)
                verticalLineTo(4.7f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6.5f, 3.2f)
                close()
                moveTo(14f, 3.2f)
                verticalLineTo(8.2f)
                horizontalLineTo(19f)
                moveTo(8.5f, 12.8f)
                horizontalLineTo(15.5f)
                moveTo(8.5f, 16.2f)
                horizontalLineTo(13f)
            }
        }
    }

    /** Command prompt >_ -> Raw Engine Debug Log */
    val RawLogTerminal: ImageVector by lazy {
        icon("RawLogTerminal") {
            stroke(1.95f) {
                moveTo(4.5f, 16.5f)
                lineTo(10f, 11.5f)
                lineTo(4.5f, 6.5f)
                moveTo(12f, 17.5f)
                horizontalLineTo(19.5f)
            }
        }
    }

    /** Upward arrow out of tray -> Export Report */
    val ExportReport: ImageVector by lazy {
        icon("ExportReport") {
            stroke(1.9f) {
                moveTo(12f, 15f)
                verticalLineTo(4f)
                moveTo(8f, 8f)
                lineTo(12f, 4f)
                lineTo(16f, 8f)
                moveTo(4.5f, 14.5f)
                verticalLineTo(18f)
                arcTo(2f, 2f, 0f, false, false, 6.5f, 20f)
                horizontalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, false, 19.5f, 18f)
                verticalLineTo(14.5f)
            }
        }
    }

    /** System image disc -> .vrom ROM File */
    val RomDisc: ImageVector by lazy {
        icon("RomDisc") {
            stroke(1.85f) {
                moveTo(20.8f, 12f)
                arcTo(8.8f, 8.8f, 0f, true, true, 3.2f, 12f)
                arcTo(8.8f, 8.8f, 0f, true, true, 20.8f, 12f)
                moveTo(14.6f, 12f)
                arcTo(2.6f, 2.6f, 0f, true, true, 9.4f, 12f)
                arcTo(2.6f, 2.6f, 0f, true, true, 14.6f, 12f)
            }
        }
    }

    /** Dual opposing sync arrows -> Rescan Local Storage */
    val ScanRefresh: ImageVector by lazy {
        icon("ScanRefresh") {
            stroke(1.9f) {
                moveTo(20f, 10.5f)
                arcTo(8.2f, 8.2f, 0f, false, false, 6.2f, 6.2f)
                moveTo(4.5f, 3.5f)
                verticalLineTo(7.2f)
                horizontalLineTo(8.2f)
                moveTo(4f, 13.5f)
                arcTo(8.2f, 8.2f, 0f, false, false, 17.8f, 17.8f)
                moveTo(19.5f, 20.5f)
                verticalLineTo(16.8f)
                horizontalLineTo(15.8f)
            }
        }
    }

    /** Half-filled contrast disc -> Light / Dark / System Theme */
    val AppearanceTheme: ImageVector by lazy {
        icon("AppearanceTheme") {
            stroke(1.9f) {
                moveTo(20.6f, 12f)
                arcTo(8.6f, 8.6f, 0f, true, true, 3.4f, 12f)
                arcTo(8.6f, 8.6f, 0f, true, true, 20.6f, 12f)
            }
            fill {
                moveTo(12f, 3.4f)
                arcTo(8.6f, 8.6f, 0f, false, false, 12f, 20.6f)
                close()
            }
        }
    }

    // --- Container Display Bottom Dock ---

    /** Home outline -> Guest Android Home key */
    val NavHome: ImageVector by lazy {
        icon("NavHome") {
            stroke(1.9f) {
                moveTo(4.2f, 10.5f)
                lineTo(12f, 4f)
                lineTo(19.8f, 10.5f)
                verticalLineTo(18.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 18.3f, 20f)
                horizontalLineTo(5.7f)
                arcTo(1.5f, 1.5f, 0f, false, true, 4.2f, 18.5f)
                close()
            }
        }
    }

    /** Rounded square outline -> Guest Android Recents / Overview key */
    val NavRecents: ImageVector by lazy {
        icon("NavRecents") {
            stroke(1.9f) {
                moveTo(6.5f, 4.8f)
                horizontalLineTo(17.5f)
                arcTo(1.7f, 1.7f, 0f, false, true, 19.2f, 6.5f)
                verticalLineTo(17.5f)
                arcTo(1.7f, 1.7f, 0f, false, true, 17.5f, 19.2f)
                horizontalLineTo(6.5f)
                arcTo(1.7f, 1.7f, 0f, false, true, 4.8f, 17.5f)
                verticalLineTo(6.5f)
                arcTo(1.7f, 1.7f, 0f, false, true, 6.5f, 4.8f)
                close()
            }
        }
    }

    /** Notification bell -> Expand Guest Notification Shade */
    val GuestNotificationBell: ImageVector by lazy {
        icon("GuestNotificationBell") {
            stroke(1.9f) {
                moveTo(18f, 14.5f)
                verticalLineTo(10f)
                arcTo(6f, 6f, 0f, false, false, 6f, 10f)
                verticalLineTo(14.5f)
                lineTo(4.4f, 16.8f)
                arcTo(0.8f, 0.8f, 0f, false, false, 5.1f, 18f)
                horizontalLineTo(18.9f)
                arcTo(0.8f, 0.8f, 0f, false, false, 19.6f, 16.8f)
                close()
                moveTo(9.8f, 18f)
                arcTo(2.3f, 2.3f, 0f, false, false, 14.2f, 18f)
            }
        }
    }

    /** Exit frame with left arrow -> Return to Host App */
    val ExitToHost: ImageVector by lazy {
        icon("ExitToHost") {
            stroke(1.9f) {
                moveTo(10.5f, 4.5f)
                horizontalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 19.5f, 6.5f)
                verticalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 17.5f, 19.5f)
                horizontalLineTo(10.5f)
                moveTo(14.5f, 12f)
                horizontalLineTo(4.5f)
                moveTo(8f, 8.5f)
                lineTo(4.5f, 12f)
                lineTo(8f, 15.5f)
            }
        }
    }

    // --- Create Virtual Machine Flow ---

    /** Concentric geometric C-arc emblem -> ColorOS built-in environment */
    val ColorOsEmblem: ImageVector by lazy {
        icon("ColorOsEmblem") {
            stroke(2f) {
                // Outer C arc
                moveTo(18.2f, 7.6f)
                arcTo(7.8f, 7.8f, 0f, true, false, 18.2f, 16.4f)
                // Inner accent circle
                moveTo(15.2f, 12f)
                arcTo(3.2f, 3.2f, 0f, true, true, 8.8f, 12f)
                arcTo(3.2f, 3.2f, 0f, true, true, 15.2f, 12f)
            }
        }
    }

    /** Cloud with downward arrow -> Download built-in ROM */
    val DownloadCloud: ImageVector by lazy {
        icon("DownloadCloud") {
            stroke(1.9f) {
                moveTo(7.2f, 17f)
                horizontalLineTo(6.5f)
                arcTo(4f, 4f, 0f, false, true, 5.8f, 9.1f)
                arcTo(5.6f, 5.6f, 0f, false, true, 16.6f, 7.6f)
                arcTo(4f, 4f, 0f, false, true, 17.5f, 15.5f)
                horizontalLineTo(16.8f)
                moveTo(12f, 11.5f)
                verticalLineTo(20f)
                moveTo(9f, 17f)
                lineTo(12f, 20f)
                lineTo(15f, 17f)
            }
        }
    }

    /** Folder outline -> Pick local .vrom file */
    val LocalFile: ImageVector by lazy {
        icon("LocalFile") {
            stroke(1.9f) {
                moveTo(3.5f, 6.5f)
                arcTo(2f, 2f, 0f, false, true, 5.5f, 4.5f)
                horizontalLineTo(9.4f)
                lineTo(11.4f, 7f)
                horizontalLineTo(18.5f)
                arcTo(2f, 2f, 0f, false, true, 20.5f, 9f)
                verticalLineTo(17.5f)
                arcTo(2f, 2f, 0f, false, true, 18.5f, 19.5f)
                horizontalLineTo(5.5f)
                arcTo(2f, 2f, 0f, false, true, 3.5f, 17.5f)
                close()
            }
        }
    }

    /** Frame with resolution diagonal arrows -> Display Resolution & RAM */
    val DisplaySpec: ImageVector by lazy {
        icon("DisplaySpec") {
            stroke(1.9f) {
                moveTo(5.5f, 4f)
                horizontalLineTo(18.5f)
                arcTo(2f, 2f, 0f, false, true, 20.5f, 6f)
                verticalLineTo(18f)
                arcTo(2f, 2f, 0f, false, true, 18.5f, 20f)
                horizontalLineTo(5.5f)
                arcTo(2f, 2f, 0f, false, true, 3.5f, 18f)
                verticalLineTo(6f)
                arcTo(2f, 2f, 0f, false, true, 5.5f, 4f)
                close()
                moveTo(14.5f, 7.5f)
                horizontalLineTo(17f)
                verticalLineTo(10f)
                moveTo(9.5f, 16.5f)
                horizontalLineTo(7f)
                verticalLineTo(14f)
                moveTo(17f, 7.5f)
                lineTo(7f, 16.5f)
            }
        }
    }

    /** Pencil stroke -> Instance Name */
    val EditName: ImageVector by lazy {
        icon("EditName") {
            stroke(1.9f) {
                moveTo(4.5f, 19.5f)
                lineTo(5.8f, 15.2f)
                lineTo(15.6f, 5.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.2f, 5.4f)
                lineTo(18.6f, 5.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.6f, 8.4f)
                lineTo(8.8f, 18.2f)
                close()
                moveTo(13.5f, 7.5f)
                lineTo(16.5f, 10.5f)
            }
        }
    }

    /** Interlocking module / hook emblem -> LSPosed (Vector) Xposed Framework */
    val LSPosedHook: ImageVector by lazy {
        icon("LSPosedHook") {
            stroke(1.9f) {
                // Rounded hexagonal framework frame
                moveTo(12f, 3f)
                lineTo(19.5f, 7.3f)
                verticalLineTo(16.7f)
                lineTo(12f, 21f)
                lineTo(4.5f, 16.7f)
                verticalLineTo(7.3f)
                close()
                // Crisp X hook intersection inside
                moveTo(8.8f, 9f)
                lineTo(15.2f, 15.4f)
                moveTo(15.2f, 9f)
                lineTo(8.8f, 15.4f)
            }
        }
    }

    /** Crisp lightning bolt -> Quick Create from templates */
    val QuickBolt: ImageVector by lazy {
        icon("QuickBolt") {
            stroke(1.9f) {
                moveTo(13.2f, 3f)
                lineTo(5.8f, 13.2f)
                horizontalLineTo(11.6f)
                lineTo(10.8f, 21f)
                lineTo(18.2f, 10.8f)
                horizontalLineTo(12.4f)
                close()
            }
        }
    }

    /** Minimal Android head silhouette -> Android OS Version selector */
    val AndroidVersion: ImageVector by lazy {
        icon("AndroidVersion") {
            stroke(1.9f) {
                // Dome arc
                moveTo(4.5f, 17.5f)
                horizontalLineTo(19.5f)
                moveTo(5.2f, 17.5f)
                arcTo(6.8f, 6.8f, 0f, false, true, 18.8f, 17.5f)
                // Antennae
                moveTo(8.4f, 11.4f)
                lineTo(6.6f, 7.6f)
                moveTo(15.6f, 11.4f)
                lineTo(17.4f, 7.6f)
            }
            fill {
                moveTo(10.1f, 14.3f)
                arcTo(0.95f, 0.95f, 0f, true, true, 8.2f, 14.3f)
                arcTo(0.95f, 0.95f, 0f, true, true, 10.1f, 14.3f)
                moveTo(15.8f, 14.3f)
                arcTo(0.95f, 0.95f, 0f, true, true, 13.9f, 14.3f)
                arcTo(0.95f, 0.95f, 0f, true, true, 15.8f, 14.3f)
            }
        }
    }
}
