package com.wdtt.plus

internal const val TUNNEL_WORKERS_PER_GROUP = 9
internal const val APP_MAX_WORKERS = 108

// PanksVPN: число потоков выбирается с шагом 1 (от 1 до предела профиля или 108).
internal const val TUNNEL_MIN_WORKERS = 1
internal const val DEFAULT_TUNNEL_WORKERS = 10

internal fun normalizeTunnelWorkerCount(requested: Int, profileMaxWorkers: Int = 0): Int {
    val maximum = profileMaxWorkers.takeIf { it >= TUNNEL_MIN_WORKERS }
        ?.coerceAtMost(APP_MAX_WORKERS)
        ?: APP_MAX_WORKERS
    return requested.coerceIn(TUNNEL_MIN_WORKERS, maximum)
}

internal fun reconcileTunnelWorkerCountForProfileLimit(
    selectedWorkers: Int,
    previousProfileMaxWorkers: Int?,
    currentProfileMaxWorkers: Int,
    remoteManaged: Boolean,
): Int {
    val normalizedCurrent = normalizeTunnelWorkerCount(
        selectedWorkers,
        currentProfileMaxWorkers,
    )
    if (!remoteManaged || currentProfileMaxWorkers !in TUNNEL_WORKERS_PER_GROUP..APP_MAX_WORKERS) {
        return normalizedCurrent
    }
    if (currentProfileMaxWorkers % TUNNEL_WORKERS_PER_GROUP != 0) return normalizedCurrent

    val previousLimit = previousProfileMaxWorkers?.takeIf {
        it in TUNNEL_WORKERS_PER_GROUP..APP_MAX_WORKERS &&
            it % TUNNEL_WORKERS_PER_GROUP == 0
    }
    if (previousLimit == null) return currentProfileMaxWorkers

    val selectedAtPreviousCeiling = normalizeTunnelWorkerCount(
        selectedWorkers,
        previousLimit,
    ) == previousLimit
    return if (currentProfileMaxWorkers > previousLimit && selectedAtPreviousCeiling) {
        currentProfileMaxWorkers
    } else {
        normalizedCurrent
    }
}
