package dev.local.permissiontester

enum class Status(val label: String) {
    GRANTED("Granted"), DENIED("Denied"), RESTRICTED("Restricted"),
    UNSUPPORTED("Unsupported"), EMPTY("No selection")
}

data class Result(val name: String, val status: Status, val detail: String)

fun permissionStatus(supported: Boolean, granted: Boolean, policyBlocked: Boolean?) = when {
    !supported -> Status.UNSUPPORTED
    granted -> Status.GRANTED
    policyBlocked == true -> Status.RESTRICTED
    else -> Status.DENIED
}

fun selectionStatus(available: Boolean, readable: Boolean?) = when (readable) {
    true -> Status.GRANTED
    false -> Status.DENIED
    null -> if (available) Status.EMPTY else Status.UNSUPPORTED
}

fun report(device: String, timestamp: String, checks: List<Result>) = buildString {
    appendLine("Permission Tester • Compatibility report")
    if (BuildConfig.BASIC) appendLine("Basic build • SMS and call history excluded from testing.")
    appendLine(timestamp)
    appendLine(device)
    appendLine()
    checks.forEach { appendLine("${it.name}: ${it.status.label}\n${it.detail}\n") }
    appendLine("Grant snapshot only. No content or hardware was read.")
    appendLine("Denied includes permissions never requested. Restricted indicates confirmed policy.")
}
