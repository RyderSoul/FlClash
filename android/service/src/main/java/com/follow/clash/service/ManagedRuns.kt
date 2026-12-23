package com.follow.clash.service

import com.follow.clash.common.RunId
import com.follow.clash.service.models.VpnOptions
import java.util.concurrent.atomic.AtomicReference

interface RunResources {
    fun startModules()

    fun stopModules()

    /** Null for a service that has none. */
    fun openTunnel(options: VpnOptions): Tunnel?
}

interface Tunnel {
    fun attach()

    fun discard()

    fun detach()
}

/** [end] invalidates the run at once, never waiting for a start in flight, and releases only what it took. */
class ManagedRuns(private val resources: RunResources) {
    private class Run(val id: RunId) {
        var tunnel: Tunnel? = null
    }

    private val lock = Any()
    private val current = AtomicReference<Run?>()
    private var opened: Run? = null
    private var modulesStarted = false
    private var inStandby = false

    fun start(id: RunId, options: VpnOptions, admitted: () -> Boolean) {
        val run = Run(id)
        var keepStandbyOnFailure = false
        try {
            synchronized(lock) {
                keepStandbyOnFailure = inStandby
                inStandby = false
                opened?.let { release(it, stopModules = true) }
                opened = run
                current.set(run)
                if (!modulesStarted) {
                    resources.startModules()
                    modulesStarted = true
                }
            }
            val tunnel = resources.openTunnel(options) ?: return
            synchronized(lock) {
                // Taken before the Core has it: a Core that fails to take the descriptor still
                // leaves the system routing into it, so the failure has to release it too.
                if (current.get() !== run || !admitted()) {
                    tunnel.discard()
                    error("The run ended before its tunnel was handed over")
                }
                run.tunnel = tunnel
                tunnel.attach()
            }
        } catch (error: Exception) {
            current.compareAndSet(run, null)
            synchronized(lock) {
                val keepModules = keepStandbyOnFailure && !inStandby && opened === run
                if (keepModules) {
                    inStandby = true
                    release(run, stopModules = false)
                } else {
                    release(run, stopModules = !inStandby)
                }
            }
            throw error
        }
    }

    fun standby() {
        current.set(null)
        synchronized(lock) {
            inStandby = true
            opened?.let { release(it, stopModules = false) }
            if (!modulesStarted) {
                resources.startModules()
                modulesStarted = true
            }
        }
    }

    fun holds(id: RunId): Boolean = current.get()?.id == id

    fun end(): RunId? {
        val run = current.getAndSet(null)
        synchronized(lock) {
            inStandby = false
            val target = run ?: opened
            if (target != null) {
                release(target, stopModules = true)
            } else if (modulesStarted) {
                modulesStarted = false
                resources.stopModules()
            }
        }
        return run?.id
    }

    private fun release(run: Run, stopModules: Boolean) {
        if (opened === run) {
            opened = null
        }
        try {
            if (stopModules && modulesStarted) {
                modulesStarted = false
                resources.stopModules()
            }
        } finally {
            run.tunnel?.let { tunnel ->
                run.tunnel = null
                tunnel.detach()
            }
        }
    }
}
