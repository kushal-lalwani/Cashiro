package com.ritesh.cashiro.fork.ui

import androidx.compose.runtime.Composable

// Screens filled in by later phases (IPO tracker, SIPs, accounts/reconciliation, settings).

@Composable
fun IpoTrackerScreen(onBack: () -> Unit) = ForkScaffold("IPO applications", onBack) { EmptyState("Coming in the IPO phase") }

@Composable
fun SipScreen(onBack: () -> Unit) = ForkScaffold("SIPs", onBack) { EmptyState("Coming in the SIP phase") }

@Composable
fun ForkAccountsScreen(onBack: () -> Unit, openReconcile: (String) -> Unit) =
    ForkScaffold("Accounts", onBack) { EmptyState("Coming in the reconciliation phase") }

@Composable
fun ReconcileScreen(accountKey: String, onBack: () -> Unit) = ForkScaffold("Reconcile", onBack) { EmptyState(accountKey) }

@Composable
fun ForkSettingsScreen(onBack: () -> Unit) = ForkScaffold("Money-flow settings", onBack) { EmptyState("Coming in the settings phase") }
