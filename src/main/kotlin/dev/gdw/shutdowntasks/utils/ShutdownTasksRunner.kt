package dev.gdw.shutdowntasks.utils

import com.intellij.execution.Executor
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.gdw.shutdowntasks.ShutdownTasksBundle
import org.jetbrains.annotations.Nullable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Performer of closing tasks.
 *
 * Each task is awaited through a [CountDownLatch] signaled by the process
 * callbacks (termination or failed start), bounded by the configured timeout.
 * On timeout or cancellation the spawned process is destroyed so that no
 * orphan is left behind after the project closes.
 */
object ShutdownTasksRunner {

    private val LOG = Logger.getInstance(ShutdownTasksRunner::class.java)

    /** Granularity of the cancel/progress polling while a task is running. */
    private const val POLL_INTERVAL_MS = 250L

    fun runTasks(project: Project, configurationIds: List<String>, timeoutSeconds: Int) {
        if (configurationIds.isEmpty()) {
            return
        }

        // Run with a modal progress bar
        ProgressManager
            .getInstance()
            .run(
                object: Task.Modal(
                    project,
                    ShutdownTasksBundle.message("dialog.execute.modal.progressbar.title"),
                    true
                ) {
                    override fun run(indicator: ProgressIndicator) {
                        executeConfigurations(project, configurationIds, indicator, timeoutSeconds)
                    }
                }
            )
    }

    private fun executeConfigurations(
        project: Project,
        configurationIds: List<String>,
        indicator: ProgressIndicator,
        timeoutSeconds: Int
    ) {
        val totalTasks = configurationIds.size
        indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.starting", 0, totalTasks)

        for ((index, configId) in configurationIds.withIndex()) {
            // A cancellation must stop the whole batch, not just the current wait.
            if (indicator.isCanceled) {
                LOG.info("SHUTDOWN TASKS: Batch canceled, ${configurationIds.size - index} remaining task(s) skipped")
                return
            }
            try {
                executeConfiguration(project, configId, indicator, timeoutSeconds, totalTasks, index + 1)
            } catch (e: Exception) {
                LOG.error("SHUTDOWN TASKS: Error executing task $configId", e)
                indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.error", configId)
                Thread.sleep(1000)
            }
        }
    }

    private fun executeConfiguration(
        project: Project,
        configId: String,
        indicator: ProgressIndicator,
        timeoutSeconds: Int,
        totalTasks: Int,
        currentTask: Int
    ) {
        indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.starting", currentTask, totalTasks)
        indicator.fraction = 0.0
        indicator.isIndeterminate = true

        // Signaled exactly once, either by processTerminated/processNotStarted
        // of the spawned process, or by expiry of the timeout in waitForCompletion.
        val completion = CountDownLatch(1)
        val processHandlerRef = AtomicReference<ProcessHandler?>(null)
        val processStartedRef = AtomicBoolean(false)

        ApplicationManager.getApplication().invokeAndWait({
            val configurationSettings = RunnerAndConfigurationSettingsUtils.findRunnerAndConfigurationSettings(project, configId)
            val executor = DefaultRunExecutor.getRunExecutorInstance()
                ?: throw RuntimeConfigurationException("Executor not found")
            var environment = getRuntimeEnvironment(
                executor,
                configurationSettings,
                configId,
                indicator,
                currentTask,
                totalTasks,
                completion,
                processHandlerRef,
                processStartedRef
            )

            val runner = ProgramRunner.getRunner(executor.id, configurationSettings.configuration)
            if (runner == null) {
                throw RuntimeConfigurationException("Runner not found for ${configurationSettings.name}")
            } else {
                if (runner != environment.runner) {
                    environment = ExecutionEnvironmentBuilder(environment).runner(runner).build()
                }
                runner.execute(environment)
            }
        }, ModalityState.defaultModalityState())

        waitForCompletion(
            configId,
            indicator,
            completion,
            processHandlerRef,
            processStartedRef,
            timeoutSeconds,
            currentTask,
            totalTasks
        )
    }

    private fun getRuntimeEnvironment(
        executor: Executor,
        configurationSettings: RunnerAndConfigurationSettings,
        configId: String,
        indicator: ProgressIndicator,
        currentTask: Int,
        totalTasks: Int,
        completion: CountDownLatch,
        processHandlerRef: AtomicReference<ProcessHandler?>,
        processStartedRef: AtomicBoolean
    ): ExecutionEnvironment {
        val builder = ExecutionEnvironmentBuilder.createOrNull(executor, configurationSettings)
            ?: throw RuntimeConfigurationException("Builder not created for ${configurationSettings.name}")

        val environment = builder
            .activeTarget()
            .contentToReuse(null)
            .dataContext(null)
            .build(object : ProgramRunner.Callback {
                override fun processStarted(descriptor: RunContentDescriptor?) {
                    val processHandler = descriptor?.getProcessHandler()
                    LOG.debug("SHUTDOWN TASKS: Process started: $processHandler")

                    if (processHandler != null) {
                        // Register the handler before attaching the listener so that
                        // destroyProcess() is always able to reach it.
                        processHandlerRef.set(processHandler)
                        processStartedRef.set(true)
                        indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.started", currentTask, totalTasks)
                        indicator.fraction = 0.25

                        processHandler.addProcessListener(object : ProcessListener {
                            override fun startNotified(event: ProcessEvent) {
                                LOG.debug("SHUTDOWN TASKS: Process start notified: $event")
                                indicator.fraction = 0.5
                            }

                            override fun processWillTerminate(event: ProcessEvent, willBeDestroyed: Boolean) {
                                LOG.debug("SHUTDOWN TASKS: Process will terminate: $event")
                                indicator.fraction = 0.75
                            }

                            override fun processTerminated(event: ProcessEvent) {
                                LOG.debug("SHUTDOWN TASKS: Process terminated: $event with code: ${event.exitCode}")
                                indicator.fraction = 1.0
                                indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.complete", currentTask, totalTasks)
                                completion.countDown()
                            }
                        })
                    }
                }

                override fun processNotStarted(@Nullable error: Throwable?) {
                    if (error != null) {
                        LOG.error("SHUTDOWN TASKS: Process notified: $error")
                    } else {
                        LOG.warn("SHUTDOWN TASKS: Process notified: processNotStarted")
                    }
                    indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.error", configId)
                    // Do not burn the whole timeout for a task that never started.
                    completion.countDown()
                }
            }
            )

        return environment
    }

    private fun waitForCompletion(
        configId: String,
        indicator: ProgressIndicator,
        completion: CountDownLatch,
        processHandlerRef: AtomicReference<ProcessHandler?>,
        processStartedRef: AtomicBoolean,
        timeoutSeconds: Int,
        currentTask: Int,
        totalTasks: Int
    ) {
        indicator.text2 = ShutdownTasksBundle.message("dialog.execute.modal.progressbar.text2.running", currentTask, totalTasks)
        LOG.debug("SHUTDOWN TASKS: Waiting for task $configId with timeout of ${timeoutSeconds}s...")

        val startTime = System.currentTimeMillis()
        var completed = false
        var canceled = false

        while (true) {
            if (indicator.isCanceled) {
                canceled = true
                break
            }
            if (completion.await(0, TimeUnit.MILLISECONDS)) {
                completed = true
                break
            }
            val elapsedMs = System.currentTimeMillis() - startTime
            if (elapsedMs >= timeoutSeconds * 1000L) {
                break
            }
            completion.await(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            val actualElapsed = ((System.currentTimeMillis() - startTime) / 1000).toInt()
            indicator.text2 = ShutdownTasksBundle.message(
                "dialog.execute.modal.progressbar.text2.waiting",
                actualElapsed,
                timeoutSeconds,
                currentTask,
                totalTasks
            )
        }

        // Timeout or cancellation: do not leave the spawned process running.
        if (!completed) {
            destroyProcess(processHandlerRef)
        }

        val totalElapsed = ((System.currentTimeMillis() - startTime) / 1000).toInt()
        when {
            canceled -> {
                LOG.info("SHUTDOWN TASKS: Canceled by user after ${totalElapsed}s")
                indicator.text2 = ShutdownTasksBundle.message(
                    "dialog.execute.modal.progressbar.text2.canceled",
                    currentTask,
                    totalTasks
                )
            }

            completed && processStartedRef.get() -> {
                LOG.debug("SHUTDOWN TASKS: Task finished after ${totalElapsed}s")
                indicator.text2 = ShutdownTasksBundle.message(
                    "dialog.execute.modal.progressbar.text2.finished",
                    totalElapsed,
                    currentTask,
                    totalTasks
                )
            }

            else -> {
                LOG.debug("SHUTDOWN TASKS: Task $configId did not start (after ${totalElapsed}s)")
                indicator.text2 = ShutdownTasksBundle.message(
                    "dialog.execute.modal.progressbar.text2.error",
                    configId
                )
            }
        }
    }

    private fun destroyProcess(processHandlerRef: AtomicReference<ProcessHandler?>) {
        processHandlerRef.get()?.let { handler ->
            LOG.info("SHUTDOWN TASKS: Destroying still-running process after timeout or cancellation")
            handler.destroyProcess()
        }
    }
}
