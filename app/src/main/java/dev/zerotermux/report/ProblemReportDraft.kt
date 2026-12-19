package dev.zerotermux.report

import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshConnectException

/**
 * What a failure surface knows at the moment it offers "Send report". The data layer adds the
 * device and app facts and sanitizes [stack]; nothing here may carry terminal content, host
 * addresses, user names, keys or anything the person typed — the [code] stays a stable app
 * error code, never a message.
 */
internal data class ProblemReportDraft(
    val kind: ProblemKind,
    val code: String,
    val occurredAt: Long = System.currentTimeMillis(),
    /**
     * The crash trace for crashes: exception class names and frames only, messages already
     * removed; frame-checked and bounded when the report is assembled.
     */
    val stack: String? = null,
    /** The install step that failed: download, unpack or setup. */
    val phase: String? = null,
    val runtime: String? = null,
    val distribution: String? = null,
    /** The remote operating system id for SSH reports. */
    val system: String? = null,
    /** su diagnostics for a chroot start failure: which step and what su showed. */
    val detail: ReportDetail? = null,
    /** The plugin a plugin report is about. */
    val plugin: ReportPlugin? = null,
)

/** The wire id of a runtime method, matching doc/runtime.md's problem report format. */
internal fun runtimeReportId(runtime: RuntimeKind): String = when (runtime) {
    RuntimeKind.PRoot -> "proot"
    RuntimeKind.ChrootNg -> "chroot-ng"
    RuntimeKind.Chroot -> "chroot"
    RuntimeKind.Termux -> "termux"
    RuntimeKind.Avf -> "avf"
    RuntimeKind.Plugin -> "plugin"
}

/** An environment that failed to start or whose install failed, as its card or page shows it. */
internal fun environmentReportDraft(environment: LinuxEnvironment): ProblemReportDraft {
    val failure = environment.failure
    val (kind, code) = when (failure) {
        is EnvironmentFailure.Install -> ProblemKind.Install to installReportCode(failure)
        is EnvironmentFailure.RuntimeCheck ->
            ProblemKind.Start to "start.check." + supportReportCode(failure.support)
        EnvironmentFailure.PluginUnavailable -> ProblemKind.Start to "start.plugin_unavailable"
        is EnvironmentFailure.PluginScript -> ProblemKind.Start to "start.plugin_script"
        is EnvironmentFailure.BlockedByPlugin -> ProblemKind.Start to "start.blocked_by_plugin"
        EnvironmentFailure.Storage -> ProblemKind.Start to "start.storage"
        is EnvironmentFailure.Delete -> ProblemKind.Delete to "delete." + failure.name.lowercase()
        null -> ProblemKind.Start to "start.no_response"
    }
    return ProblemReportDraft(
        kind = kind,
        code = code,
        runtime = runtimeReportId(environment.runtime),
        distribution = environment.rootfs?.distribution ?: environment.distribution.name.lowercase(),
        detail = (failure as? EnvironmentFailure.RuntimeCheck)?.let { check ->
            val manager = (check.support as? RuntimeSupport.RootManagerGrantRequired)?.managerName
            val su = check.su
            when {
                su != null -> ReportDetail(
                    step = su.step.name.lowercase(),
                    kind = su.kind.wireName,
                    su = su.suPath,
                    exit = su.exitCode,
                    output = su.output,
                    manager = manager,
                )
                manager != null -> ReportDetail(
                    step = "check",
                    kind = null,
                    su = null,
                    exit = null,
                    output = null,
                    manager = manager,
                )
                else -> null
            }
        },
    )
}

/** An environment export that failed (packing tar error or destination write error). */
internal fun exportReportDraft(environment: LinuxEnvironment, failed: ExportJob.Failed): ProblemReportDraft {
    val code = if (failed.reason == ExportJob.Reason.Pack) "export.pack" else "export.io"
    return ProblemReportDraft(
        kind = ProblemKind.Export,
        code = code,
        runtime = runtimeReportId(environment.runtime),
        distribution = environment.rootfs?.distribution ?: environment.distribution.name.lowercase(),
        detail = failed.detail?.let { output ->
            ReportDetail(
                step = "pack",
                kind = "tar",
                su = null,
                exit = failed.exitCode,
                output = output,
            )
        },
    )
}

/** A catalog rootfs install that failed; [phase] is the step it stopped in. */
internal fun installReportDraft(
    reason: EnvironmentFailure.Install,
    phase: RootfsInstall.Phase?,
    runtime: RuntimeKind,
    distribution: String?,
): ProblemReportDraft = ProblemReportDraft(
    kind = ProblemKind.Install,
    code = installReportCode(reason),
    phase = phase?.name?.lowercase(),
    runtime = runtimeReportId(runtime),
    distribution = distribution,
)

/** An SSH sign-in that failed ([kind] null when a live session's reconnects gave up). */
internal fun sshReportDraft(kind: SshConnectException.Kind?, system: RemoteSystem?): ProblemReportDraft =
    ProblemReportDraft(
        kind = ProblemKind.Ssh,
        code = when (kind) {
            SshConnectException.Kind.Connect -> "ssh.connect"
            SshConnectException.Kind.HostKeyRefused -> "ssh.host_key_refused"
            SshConnectException.Kind.AuthFailed -> "ssh.auth_failed"
            SshConnectException.Kind.Session -> "ssh.session"
            SshConnectException.Kind.PermissionDenied -> "ssh.permission_denied"
            null -> "ssh.disconnect"
        },
        system = system?.id,
    )

/**
 * The crash handler's draft: the exception's class name is the code, its class-name-and-frames
 * trace the stack. The message never enters the report — it can carry whatever content the
 * failure was parsing.
 */
internal fun crashReportDraft(throwable: Throwable): ProblemReportDraft = ProblemReportDraft(
    kind = ProblemKind.Crash,
    code = throwable.javaClass.name,
    stack = throwable.reportStackTrace(),
)

private fun installReportCode(reason: EnvironmentFailure.Install): String = when (reason) {
    EnvironmentFailure.Install.NoNetwork -> "install.no_network"
    EnvironmentFailure.Install.Download -> "install.download"
    EnvironmentFailure.Install.Verify -> "install.verify"
    EnvironmentFailure.Install.Space -> "install.space"
    EnvironmentFailure.Install.Files -> "install.files"
    EnvironmentFailure.Install.AppUpdateRequired -> "install.app_update_required"
}

private fun supportReportCode(support: RuntimeSupport): String = when (support) {
    RuntimeSupport.Checking -> "checking"
    RuntimeSupport.Unasked -> "root_unasked"
    RuntimeSupport.RootRefused -> "root_refused"
    RuntimeSupport.RootFailed -> "root_failed"
    is RuntimeSupport.RootManagerGrantRequired -> "root_manager_grant_required"
    RuntimeSupport.NotRooted -> "not_rooted"
    RuntimeSupport.DeviceUnsupported -> "device_unsupported"
    RuntimeSupport.EnvironmentUnsupported -> "environment_unsupported"
    RuntimeSupport.Supported -> "supported"
}

/*
 * Drafts for failures outside environments and SSH. This package may not depend on sync,
 * plugins or ai (doc/ARCHITECTURE.md), so the app layer passes their failures in as the
 * stable lowercase ids these codes are built from.
 */

/** A sync run that failed on the app's or the service's side; [method] is webdav, workers or sftp. */
internal fun syncReportDraft(failure: String, method: String): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Sync, code = "sync.$failure.$method")

/** A plugin script that timed out, crashed or answered something unreadable. */
internal fun pluginReportDraft(failure: String, plugin: ReportPlugin, environment: LinuxEnvironment?): ProblemReportDraft =
    ProblemReportDraft(
        kind = ProblemKind.Plugin,
        code = "plugin.$failure",
        runtime = environment?.let { runtimeReportId(it.runtime) },
        distribution = environment?.let { it.rootfs?.distribution ?: it.distribution.name.lowercase() },
        plugin = plugin,
    )

/** The saved environment records could not be read back. */
internal fun environmentRecordsReportDraft(): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Data, code = "data.environments_unreadable")

/** The saved SSH hosts could not be read back. */
internal fun sshHostsReportDraft(): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Data, code = "data.ssh_hosts_unreadable")

/** The saved SSH keys could not be read back. */
internal fun sshKeysReportDraft(): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Data, code = "data.ssh_keys_unreadable")

/** The saved runtime configurations could not be read back. */
internal fun runtimeProfilesReportDraft(): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Data, code = "data.runtime_profiles_unreadable")

/** The assistant's service answered something the app could not handle. */
internal fun aiReportDraft(failure: String): ProblemReportDraft =
    ProblemReportDraft(kind = ProblemKind.Ai, code = "ai.$failure")
