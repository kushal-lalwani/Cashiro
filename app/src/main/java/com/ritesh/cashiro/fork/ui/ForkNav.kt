package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import androidx.compose.ui.unit.dp
import com.ritesh.cashiro.presentation.navigation.safeNavigate
import com.ritesh.cashiro.presentation.ui.components.ListItemPosition
import com.ritesh.cashiro.presentation.ui.components.toShape
import com.ritesh.cashiro.presentation.navigation.safePopBackStack
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.Serializable

/* Fork routes. Upstream's NavHost only calls forkGraph(...) and ForkNavigatorEffect(...). */
@Serializable object ForkHub
@Serializable object ForkReview
@Serializable data class ForkTransaction(val transactionId: Long)
@Serializable object ForkIpos
@Serializable object ForkSips
@Serializable object ForkAccounts
@Serializable data class ForkReconcile(val accountKey: String, val prefill: String? = null)
@Serializable object ForkImport
@Serializable object ForkSettings
@Serializable object ForkCardCycles
@Serializable object ForkUnreadSms

/**
 * Lets fork entry points inside upstream screens (which have no NavController) open fork screens.
 * Upstream's NavHost hosts [ForkNavigatorEffect], which performs the navigation.
 */
object ForkNavigator {
    internal val requests = MutableSharedFlow<Any>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    fun open(route: Any) { requests.tryEmit(route) }
}

@Composable
fun ForkNavigatorEffect(navController: NavController) {
    LaunchedEffect(navController) {
        ForkNavigator.requests.collect { navController.safeNavigate(it) }
    }
}

fun NavGraphBuilder.forkGraph(navController: NavController) {
    val back: () -> Unit = { navController.safePopBackStack() }
    composable<ForkHub> { ForkHubScreen(onBack = back, open = { navController.safeNavigate(it) }) }
    composable<ForkReview> { ReviewQueueScreen(onBack = back, openTransaction = { navController.safeNavigate(ForkTransaction(it)) }) }
    composable<ForkTransaction> { entry ->
        ForkTransactionScreen(entry.toRoute<ForkTransaction>().transactionId, onBack = back, openTransaction = { navController.safeNavigate(ForkTransaction(it)) })
    }
    composable<ForkIpos> { IpoTrackerScreen(onBack = back) }
    composable<ForkSips> { SipScreen(onBack = back) }
    composable<ForkAccounts> { ForkAccountsScreen(onBack = back, openReconcile = { navController.safeNavigate(ForkReconcile(it)) }) }
    composable<ForkReconcile> { entry -> entry.toRoute<ForkReconcile>().let { r -> ReconcileScreen(r.accountKey, onBack = back, prefill = r.prefill) } }
    composable<ForkImport> { StatementImportScreen(onBack = back, open = { navController.safeNavigate(it) }) }
    composable<ForkSettings> { ForkSettingsScreen(onBack = back) }
    composable<ForkUnreadSms> { UnreadSmsScreen(onBack = back) }
    composable<ForkCardCycles> {
        CardCycleScreen(onBack = back, openImport = { navController.safeNavigate(ForkImport) }, openReconcile = { navController.safeNavigate(ForkReconcile(it)) })
    }
}

/** Entry in upstream's transaction "More" menu. */
@Composable
fun ForkTransactionMenuItem(transactionId: Long, onDismissMenu: () -> Unit) {
    DropdownMenuItem(
        text = { Text("Money flow…") },
        onClick = {
            onDismissMenu()
            ForkNavigator.open(ForkTransaction(transactionId))
        },
        leadingIcon = { Icon(Icons.Rounded.SwapHoriz, contentDescription = null) },
    )
}

/** "Money flow" row in upstream's Settings list. */
@Composable
fun ForkSettingsEntry() {
    com.ritesh.cashiro.presentation.ui.components.ListItem(
        headline = { Text("Money flow", style = androidx.compose.material3.MaterialTheme.typography.bodyLarge) },
        supporting = {
            Text(
                "Transfers, card bills, refunds, IPOs, SIPs, reconciliation",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leading = { Icon(Icons.Rounded.SwapHoriz, contentDescription = null, tint = androidx.compose.material3.MaterialTheme.colorScheme.primary) },
        onClick = { ForkNavigator.open(ForkHub) },
        shape = ListItemPosition.Middle.toShape(),
        padding = PaddingValues(0.dp),
    )
}
