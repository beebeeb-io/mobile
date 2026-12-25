package io.beebeeb.drive.core

import kotlinx.coroutines.flow.StateFlow

/**
 * Everything the screens of Drive call. Passed down as a parameter, never read from a global.
 *
 * The account package (`io.beebeeb.account`) does the session, sign-in, the account's own pages and the takeover of a
 * signed-in account; those stay out of here. [plan] is the account's storage plan, null until it is read.
 */
data class Services(
    val files: FilesService,
    val transfers: TransfersService,
    val preview: PreviewService,
    val photos: PhotosService,
    val backup: BackupService,
    val sharing: SharingService,
    val requests: RequestsService,
    val settings: SettingsService,
    val system: SystemService,
    val plan: StateFlow<PlanInfo?>,
)
