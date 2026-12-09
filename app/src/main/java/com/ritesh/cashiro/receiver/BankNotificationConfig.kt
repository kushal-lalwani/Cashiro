package com.ritesh.cashiro.receiver

object BankNotificationConfig {
    private val packageToAlias = mapOf(
        "com.avanza.ambitwizfbl" to "FaysalBank",
        "finansbank.enpara" to "Enpara",
        "com.enparabank.retail" to "Enpara"
    )

    private val allowedPackages: Set<String> = packageToAlias.keys

    fun isAllowed(packageName: String): Boolean = allowedPackages.contains(packageName) || com.ritesh.cashiro.fork.ForkHooks.walletAlias(packageName) != null // Cashiro fork

    fun senderAlias(packageName: String): String? = packageToAlias[packageName] ?: com.ritesh.cashiro.fork.ForkHooks.walletAlias(packageName) // Cashiro fork

    fun extractMessage(notification: android.app.Notification): String? {
        val extras = notification.extras ?: return null
        val textKey = extras.getString("android.text")
            ?: extras.getString("android.title")
            ?: extras.getString("android.subText")
            ?: extras.getString("android.infoText")
            ?: extras.getString("android.bigText")
            ?: extras.getCharSequence("android.text")?.toString()
            ?: extras.getCharSequence("android.title")?.toString()
            ?: extras.getCharSequence("android.bigText")?.toString()
        return textKey
    }
}
