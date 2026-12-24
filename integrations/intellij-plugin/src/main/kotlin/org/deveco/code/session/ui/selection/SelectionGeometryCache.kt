package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.layout.LayoutCoordinates

internal class GeometryIdentity(val value: Any?) {
    override fun equals(other: Any?): Boolean = other is GeometryIdentity && other.value === value
    override fun hashCode(): Int = System.identityHashCode(value)
}

internal data class GeometrySnapshotKey(
    val document: GeometryIdentity,
    val revision: Long,
    val hostCoordinates: GeometryIdentity?,
    val hostCoordinatesAttached: Boolean,
    val hostViewport: SelectionRect,
    val outerList: GeometryOuterListKey?,
    val wheelRegion: SelectionRect?,
    val blocks: List<GeometryBlockKey>,
    val containers: List<GeometryContainerKey>,
    val occlusionRects: List<SelectionRect>,
)

internal data class GeometryOuterListKey(
    val coordinates: GeometryIdentity?,
    val coordinatesAttached: Boolean,
    val coordinatesBounds: SelectionRect?,
    val offsetPx: Float,
    val viewportSizePx: Float,
    val canScrollUp: Boolean,
    val canScrollDown: Boolean,
)

internal data class GeometryBlockKey(
    val block: GeometryIdentity,
    val coordinates: GeometryIdentity?,
    val coordinatesAttached: Boolean,
    val coordinatesBounds: SelectionRect?,
    val probe: GeometryIdentity?,
    val probeWidthPx: Float,
    val probeHeightPx: Float,
    val layout: GeometryIdentity?,
    val layoutWidthPx: Int,
    val layoutHeightPx: Int,
    val lineHeightPx: Float,
    val viewportKey: String?,
    val textIndex: GeometryIdentity?,
)

internal data class GeometryAxisKey(
    val state: GeometryIdentity,
    val value: Int,
    val maxValue: Int,
    val scrollable: Boolean,
    val canScrollNegative: Boolean,
    val canScrollPositive: Boolean,
)

internal data class GeometryContainerKey(
    val key: String,
    val kind: SelectionContainerKind,
    val selectionViewportKey: String?,
    val coordinates: GeometryIdentity?,
    val coordinatesAttached: Boolean,
    val coordinatesBounds: SelectionRect?,
    val vertical: GeometryAxisKey?,
    val horizontal: GeometryAxisKey?,
    val contentInset: ViewportContentInset,
    val wrap: Boolean,
    val registrationOrder: Int,
)

private data class GeometryCoordinatesKey(val attached: Boolean, val bounds: SelectionRect?)

internal fun geometrySnapshotKey(
    source: GeometrySource,
    document: SelectionDocument,
    revision: Long = 0L,
    hostCoordinates: LayoutCoordinates? = null,
): GeometrySnapshotKey {
    val coordinateKeys = HashMap<GeometryIdentity, GeometryCoordinatesKey>()
    fun coordinatesKey(coordinates: LayoutCoordinates?): GeometryCoordinatesKey? {
        if (coordinates == null) return null
        val identity = GeometryIdentity(coordinates)
        return coordinateKeys.getOrPut(identity) {
            GeometryCoordinatesKey(coordinates.isAttached, source.boundsInHost(coordinates))
        }
    }
    val hostViewport = source.hostViewport
    val outerInput = source.outerList
    val outerCoordinates = coordinatesKey(outerInput?.coordinates)
    val blockKeys = source.blocks().map { input ->
        val coordinates = coordinatesKey(input.coordinates)
        val probe = input.probe
        val layout = input.layout
        GeometryBlockKey(
            block = GeometryIdentity(input.block),
            coordinates = input.coordinates?.let(::GeometryIdentity),
            coordinatesAttached = coordinates?.attached == true,
            coordinatesBounds = coordinates?.bounds,
            probe = probe?.let { GeometryIdentity(if (it is LayoutTextGeometryProbe) it.layout else it) },
            probeWidthPx = probe?.widthPx ?: 0f,
            probeHeightPx = probe?.heightPx ?: 0f,
            layout = layout?.let(::GeometryIdentity),
            layoutWidthPx = layout?.size?.width ?: 0,
            layoutHeightPx = layout?.size?.height ?: 0,
            lineHeightPx = input.lineHeightPx,
            viewportKey = input.viewportKey,
            textIndex = source.textIndex(input.block)?.let(::GeometryIdentity),
        )
    }
    val containerKeys = source.containers().map { input ->
        val coordinates = coordinatesKey(input.coordinates)
        GeometryContainerKey(
            key = input.key,
            kind = input.kind,
            selectionViewportKey = input.selectionViewportKey,
            coordinates = input.coordinates?.let(::GeometryIdentity),
            coordinatesAttached = coordinates?.attached == true,
            coordinatesBounds = coordinates?.bounds,
            vertical = geometryAxisKey(input.verticalScrollState),
            horizontal = geometryAxisKey(input.horizontalScrollState),
            contentInset = input.contentInset,
            wrap = input.wrap,
            registrationOrder = input.registrationOrder,
        )
    }
    return GeometrySnapshotKey(
        document = GeometryIdentity(document),
        revision = revision,
        hostCoordinates = hostCoordinates?.let(::GeometryIdentity),
        hostCoordinatesAttached = hostCoordinates?.isAttached == true,
        hostViewport = hostViewport,
        outerList = outerInput?.let {
            GeometryOuterListKey(
                coordinates = it.coordinates?.let(::GeometryIdentity),
                coordinatesAttached = outerCoordinates?.attached == true,
                coordinatesBounds = outerCoordinates?.bounds,
                offsetPx = it.offsetPx,
                viewportSizePx = it.viewportSizePx,
                canScrollUp = it.canScrollUp,
                canScrollDown = it.canScrollDown,
            )
        },
        wheelRegion = source.wheelRegion,
        blocks = blockKeys,
        containers = containerKeys,
        occlusionRects = source.occlusionRects(),
    )
}

private fun geometryAxisKey(state: ScrollState?): GeometryAxisKey? = state?.let {
    val value = it.value
    val maxValue = it.maxValue
    GeometryAxisKey(
        state = GeometryIdentity(it),
        value = value,
        maxValue = maxValue,
        scrollable = maxValue > 0,
        canScrollNegative = value > 0,
        canScrollPositive = value < maxValue,
    )
}

internal class GeometrySnapshotCache {
    private var cachedKey: GeometrySnapshotKey? = null
    private var cachedSnapshot: GeometrySnapshot? = null

    fun snapshot(
        source: GeometrySource,
        document: SelectionDocument,
        revision: Long = 0L,
        hostCoordinates: LayoutCoordinates? = null,
    ): GeometrySnapshot {
        val key = geometrySnapshotKey(source, document, revision, hostCoordinates)
        val cached = cachedSnapshot
        if (cached != null && cachedKey == key) return cached
        return buildGeometrySnapshot(source, document).also {
            cachedKey = key
            cachedSnapshot = it
        }
    }

    fun clear() {
        cachedKey = null
        cachedSnapshot = null
    }
}
