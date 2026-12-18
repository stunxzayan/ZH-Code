package dev.zhcode.app.termux

import android.content.Context
import android.content.Intent

/**
 * Sends a shell command to the Termux app through its RUN_COMMAND service.
 *
 * Requires Termux to allow external commands (`allow-external-apps=true` in
 * ~/.termux/termux.properties) and the caller to hold
 * com.termux.permission.RUN_COMMAND.
 */
object TermuxRelay {
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val TERMUX_SH = "/data/data/com.termux/files/usr/bin/sh"

    fun relay(context: Context, command: String): Boolean {
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra(EXTRA_PATH, TERMUX_SH)
            putExtra(EXTRA_ARGUMENTS, arrayOf("-c", command))
            putExtra(EXTRA_BACKGROUND, true)
        }
        return runCatching {
            context.startService(intent)
            true
        }.getOrDefault(false)
    }

    /** Starts (or leaves alone) the host bootstrap script in $HOME/.zh/serve.sh. */
    fun startHost(context: Context, password: String): Boolean {
        require(password.matches(Regex("[a-f0-9]{64}")))
        val cmd = "OPENCODE_SERVER_PASSWORD='$password' sh \$HOME/.zh/serve.sh"
        return relay(context, cmd)
    }

    fun control(context: Context, action: String): Boolean {
        require(action in setOf("pause", "resume", "strict-on", "strict-off", "direct", "warp", "invalidate-proof"))
        return relay(context, "sh \$HOME/.zh/control.sh '$action'")
    }

    fun verify(context: Context, ipv6: String): Boolean {
        require(ipv6.matches(Regex("[a-fA-F0-9:]{2,45}")))
        return relay(context, "sh \$HOME/.zh/verify.sh '$ipv6'")
    }

    /**
     * Invalidates the old route proof and asks the idempotent host launcher to
     * bring the lane back. `up.sh` takes `lane.lock`, verifies `/__zh/status`
     * identity and never scans for or kills another process.
     */
    fun restartLane(context: Context): Boolean =
        relay(context, "sh \$HOME/.zh/control.sh invalidate-proof; sh \$HOME/.zh/up.sh")
}
