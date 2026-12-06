package io.zerotermux.next.ssh.data

import io.zerotermux.next.ssh.SecurityKeyEvents
import kotlinx.coroutines.delay

/** Answers as if a security key were connected and then touched, after the time a person would take. */
internal val MockSecurityKey = SecurityKeyEvents(
    connected = { delay(1_500) },
    touched = { delay(2_000) },
)
