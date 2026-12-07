package didzapp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.management.ListenerNotFoundException;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.GarbageCollectorMXBean;
import com.sun.management.GcInfo;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;

import didzapp.hf_translator.Translator;
import didzapp.hf_translator.Translator.Platform;

public class HostMemoryManagemant {
	private static volatile long memoryLimitBytes = 1024L * 1024L * 1024L;// 1-GB default
	private static volatile double saftyMargin = 0.0; // 0% default
	private static volatile long refreshRate = 3000L;// 3 sec default
	private static volatile long lastMemoryCheckTimestamp = 0;
	private static AtomicBoolean autoRefreshMemoryLimits = new AtomicBoolean(
			false);
	private final static AtomicLong reservedMemoryBytes = new AtomicLong(
			0);
	private static final AtomicLong totalMemoryUsage = new AtomicLong(
			0);
	private static final AtomicLong totalCompletedTasks = new AtomicLong(
			0);
	private final static AtomicLong taskIds = new AtomicLong(
			0);
	private final static Map<Long, TaskReservation> activeTasks = new ConcurrentHashMap<>();
	private final static Map<String, TaskStatistics> taskStatistics = new ConcurrentHashMap<>();
	private static final Object memoryCheckLock = new Object();
	private final static AtomicBoolean resourceHalvinglock = new AtomicBoolean(
			false);
// Application slowdown signal
	public static volatile boolean slowdownRequired = false;

	/**
	 * Sets the maximum amount of memory for application to use.
	 *
	 */
	public static void setHostMemoryLimitMB(long applicationMemoryLimitMB) {
		if (applicationMemoryLimitMB > -1) {
			try {
				memoryLimitBytes = Math.multiplyExact(applicationMemoryLimitMB, 1024L * 1024L);
			} catch (ArithmeticException _) {
				memoryLimitBytes = Long.MAX_VALUE;
			}
			autoRefreshMemoryLimits.set(false);
		} else {
			memoryLimitBytes = Math.multiplyExact(getRecommendedMemoryBudgetMB(), 1024L * 1024L);
			autoRefreshMemoryLimits.set(true);
		}
		T_Log.log("Memory Limit: " + memoryLimitBytes + " : Auto Refresh: " + autoRefreshMemoryLimits); //$NON-NLS-1$ //$NON-NLS-2$
	}

	/**
	 * Sets the maximum amount of memory for application to use.
	 *
	 */
	public static void setHostMemoryRefreshRateSec(long refreshRateSec) {
		if (refreshRateSec > -1) {
			refreshRate = refreshRateSec * 1000;// millis
			GCMonitor.shutdown();
			GCMonitor.start();
		}
		T_Log.log("Refresh Rate: " + refreshRate); //$NON-NLS-1$
	}

	/*
	 * Sets the maximum amount of memory added to be reserved or overestimated for
	 * memory reservations and conservation.
	 *
	 */
	public static void setHostMemorySafetyMargin(double saftyMargin0to1Double) {
		if (Double.isFinite(saftyMargin0to1Double) && saftyMargin0to1Double >= 0.0 && saftyMargin0to1Double <= 1.0) {
			saftyMargin = saftyMargin0to1Double;
		}
		T_Log.log("Memory Margin: " + saftyMargin); //$NON-NLS-1$
	}

	/**
	 * Holds a reservation until the task finishes.
	 */
	private static class TaskReservation {
		private final long id;
		private final String taskName;
		private final long memoryBytes;

		private TaskReservation(long id, String taskName, long memoryBytes) {
			this.id = id;
			this.taskName = taskName;
			this.memoryBytes = memoryBytes;
		}
	}

	/**
	 * Handle returned to the calling thread. AutoCloseable ensures reservations can
	 * be released using try-with-resources.
	 */
	public static class TaskHandle implements AutoCloseable {
		private final TaskReservation reservation;
		private final Map<Long, Long> trackedThreads = new ConcurrentHashMap<>();
		private final Map<Long, Process> trackedProcesses = new ConcurrentHashMap<>();
		private final Map<Long, Long> trackedProcessMaxUsage = new ConcurrentHashMap<>();
		private final AtomicLong totalAllocatedBytes = new AtomicLong(
				0);
		private final ScheduledExecutorService processMonitor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(
					r,
					"TaskProcessMonitor"); //$NON-NLS-1$
			thread.setDaemon(true);
			return thread;
		});
		private final AtomicBoolean monitorStarted = new AtomicBoolean(
				false);
		private final AtomicBoolean closed = new AtomicBoolean(
				false);

		private static ThreadMXBean getThreadMXBean() {
			ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
			bean.setThreadAllocatedMemoryEnabled(true);
			return bean;
		}

		public void putRegisteredThreads(Map<Long, Long> trackedThreadsMap) {
			trackedThreadsMap.forEach(this.trackedThreads::putIfAbsent);
		}

		public Map<Long, Long> getRegisteredThreads() {
			return this.trackedThreads;
		}

		public void putRegisteredProcesses(Map<Long, Process> trackedProcessesMap) {
			trackedProcessesMap.forEach(this.trackedProcesses::putIfAbsent);
		}

		public Map<Long, Process> getRegisteredProcesses() {
			return this.trackedProcesses;
		}

		public void registerThread(Thread thread) {
			ThreadMXBean bean = getThreadMXBean();
			if (bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()) {
				long threadId = thread.threadId();
				long allocated = bean.getThreadAllocatedBytes(threadId);
				if (allocated >= 0) {
					this.trackedThreads.putIfAbsent(Long.valueOf(threadId), Long.valueOf(allocated));
				}
			} else {
				T_Log.log("Error Thread Is Not Allocated Memory Supported or Thread Is Not Allocated Memory Enabled()"); //$NON-NLS-1$
			}
		}

		public synchronized void registerProcess(Process process) {
			Objects.requireNonNull(process, "process"); //$NON-NLS-1$
			if (this.closed.get()) {
				throw new IllegalStateException(
						"TaskHandle Is Already Closed"); //$NON-NLS-1$
			}
			long pid = process.pid();
			this.trackedProcesses.put(Long.valueOf(pid), process);
			// Remove the process when it exits.
			// Do NOT shut down the shared monitor here.
			process.onExit().whenComplete((_, _) -> {
				this.trackedProcesses.remove(Long.valueOf(pid), process);
			});
			// Start only one monitoring job per TaskHandle.
			if (this.monitorStarted.compareAndSet(false, true)) {
				long period = Math.max(1L, refreshRate / 2);
				try {
					this.processMonitor.scheduleWithFixedDelay(this::monitorProcesses, 0L, period, TimeUnit.MILLISECONDS);
				} catch (RuntimeException e) {
					this.monitorStarted.set(false);
					this.trackedProcesses.remove(Long.valueOf(pid), process);
					throw e;
				}
			}
		}

		private void monitorProcesses() {
			if (this.closed.get()) {
				return;
			}
			for (Map.Entry<Long, Process> entry : this.trackedProcesses.entrySet()) {
				try {
					long pid = entry.getKey().longValue();
					Process process = entry.getValue();
					if (!process.isAlive()) {
						this.trackedProcesses.remove(Long.valueOf(pid), process);
						continue;
					}
					long allocated = Translator.platformRuningOn == Platform.WINDOWS ? getProcessMemoryBytesWindows(
							pid) : Translator.platformRuningOn == Platform.LINUX ? getProcessMemoryBytesLinux(pid) : -1L;
					if (allocated >= 0) {
						this.trackedProcessMaxUsage.merge(Long.valueOf(pid), Long.valueOf(allocated), Math::max);
					}
				} catch (RuntimeException e) {
					T_Log.log("Error While Monitoring Task Process", e); //$NON-NLS-1$
				}
			}
		}

		private static long getProcessMemoryBytesWindows(long pid) {
			Process powershell = null;
			try {
				ProcessBuilder builder = new ProcessBuilder(
						"powershell.exe", //$NON-NLS-1$
						"-NoProfile", //$NON-NLS-1$
						"-NonInteractive", //$NON-NLS-1$
						"-Command", //$NON-NLS-1$
						"(Get-Process -Id " + pid + ").WorkingSet64"); //$NON-NLS-1$ //$NON-NLS-2$
				builder.redirectErrorStream(true);
				powershell = builder.start();
				// Never wait indefinitely for PowerShell.
				if (!powershell.waitFor(2, TimeUnit.SECONDS)) {
					powershell.destroyForcibly();
					powershell.waitFor(1, TimeUnit.SECONDS);
					return -1L;
				}
				if (powershell.exitValue() != 0) {
					return -1L;
				}
				try (BufferedReader reader = new BufferedReader(
						new InputStreamReader(
								powershell.getInputStream()))) {
					String output = reader.readLine();
					return output == null ? -1L : Long.parseLong(output.trim());
				}
			} catch (InterruptedException e) {
				T_Log.log("Interupted At Process Monitor On Windows", e, true); //$NON-NLS-1$
				powershell.destroyForcibly();
				Thread.currentThread().interrupt();
				return -1L;
			} catch (IOException | NumberFormatException e) {
				T_Log.log("Error While Reading Process Memory Usage On Windows", e); //$NON-NLS-1$
				return -1L;
			} finally {
				if (powershell != null && powershell.isAlive()) {
					powershell.destroyForcibly();
				}
			}
		}

		private static long getProcessMemoryBytesLinux(long pid) {
			Path status = Path.of("/proc", String.valueOf(pid), "status"); //$NON-NLS-1$ //$NON-NLS-2$
			try (Stream<String> lines = Files.lines(status)) {
				return lines.filter(line -> line.startsWith("VmRSS:")) //$NON-NLS-1$
						.map(line -> line.replace("VmRSS:", "").trim()) //$NON-NLS-1$ //$NON-NLS-2$
						.map(line -> line.replace("kB", "").trim()) //$NON-NLS-1$ //$NON-NLS-2$
						.mapToLong(Long::parseLong)
						.findFirst()
						.orElse(-1L) * 1024;
			} catch (NumberFormatException | IOException e) {
				T_Log.log("Error While Reading Process Memory Usage On Linux", e); //$NON-NLS-1$
				return -1L;
			}
		}

		public void unregisterThread(Thread thread) {
			long threadId = thread.threadId();
			Long before = this.trackedThreads.remove(Long.valueOf(threadId));
			if (before != null) {
				long after = getThreadMXBean().getThreadAllocatedBytes(threadId);
				if (after >= before.longValue()) {
					this.totalAllocatedBytes.addAndGet(after - before.longValue());
				}
			}
		}

		public long getTotalAllocatedBytes() {
			long maxProcessUsage = this.trackedProcessMaxUsage.values().stream().mapToLong(Long::longValue).sum();
			return this.totalAllocatedBytes.get() + maxProcessUsage;
		}

		private TaskHandle(TaskReservation reservation) {
			this.reservation = reservation;
		}

		public String getTaskName() {
			return this.reservation.taskName;
		}

		public long getReservedMemoryMB() {
			return this.reservation.memoryBytes / (1024L * 1024L);
		}

		public long getAverageUsageMB() {
			return getAverageTaskUsageMB(getTaskName());
		}

		public long getMaximumUsageMB() {
			return getMaximumTaskUsageMB(getTaskName());
		}

		public long getMinimumUsageMB() {
			return getMinimumTaskUsageMB(getTaskName());
		}

		/**
		 * Execute a task and track its memory usage statistics.
		 * 
		 * @return
		 */
		public <T> T trackTask(String taskName, final TaskAction<T> action) throws Exception {
			return trackTask(taskName, -1, action);
		}

		/**
		 * Execute a task and track its memory usage statistics.
		 * 
		 * @param <T>
		 */
		@SuppressWarnings("resource")
		public <T> T trackTask(String taskName, long memoryAllocationOverride, final TaskAction<T> action) throws Exception {
			AtomicReference<TaskResult<T>> taskResult = new AtomicReference<>();
			AtomicReference<Exception> taskException = new AtomicReference<>();
			Thread thread = new Thread(
					() -> {
						try {
							TaskResult<T> result = executeAndReturnResult(taskName, memoryAllocationOverride, action);
							this.totalAllocatedBytes.addAndGet(result.getTaskHandle().getTotalAllocatedBytes());
							taskResult.set(result);
						} catch (Exception e) {
							taskException.set(e);
						}
					});
			registerThread(thread);
			try {
				thread.start();
				thread.join();
				if (taskException.get() != null) {
					throw taskException.get();
				}
				return taskResult.get().getResult();
			} finally {
				unregisterThread(thread);
			}
		}

		@Override
		public void close() {
			if (this.closed.compareAndSet(false, true)) {
				this.processMonitor.shutdownNow();
				this.trackedProcesses.clear();
				this.trackedThreads.clear();
				release(this.reservation);
			}
		}
	}

	public static class TaskResult<T> {
		private T result;
		private TaskHandle taskHandle;

		public TaskResult(T result, TaskHandle taskHandle) {
			this.result = result;
			this.taskHandle = taskHandle;
		}

		public T getResult() {
			return this.result;
		}

		public TaskHandle getTaskHandle() {
			return this.taskHandle;
		}
	}

	/**
	 * Object For Updating Single Task Statistics.
	 */
	public static class TaskStatistics {
		private final AtomicLong executionCount = new AtomicLong();
		private final AtomicLong totalAllocatedBytes = new AtomicLong();
		private final AtomicLong maximumAllocatedBytes = new AtomicLong();
		private final AtomicLong minimumAllocatedBytes = new AtomicLong(
				Long.MAX_VALUE);
		private final AtomicLong averageAllocatedBytes = new AtomicLong();

		public void recordUsage(String taskName, long allocatedBytes) {
			this.totalAllocatedBytes.addAndGet(allocatedBytes);
			totalMemoryUsage.addAndGet(allocatedBytes);
			this.executionCount.incrementAndGet();
			totalCompletedTasks.incrementAndGet();
			this.maximumAllocatedBytes.accumulateAndGet(allocatedBytes, Math::max);
			this.minimumAllocatedBytes.accumulateAndGet(allocatedBytes, Math::min);
			this.averageAllocatedBytes.set(this.totalAllocatedBytes.get() / this.executionCount.get());
			if (this.totalAllocatedBytes.get() > 0.75 * Long.MAX_VALUE) {
				if (resourceHalvinglock.compareAndSet(false, true)) {
					try {
						if (this.totalAllocatedBytes.get() > 0.75 * Long.MAX_VALUE) {
							this.executionCount.set(this.executionCount.get() / 2);
							this.totalAllocatedBytes.set(this.totalAllocatedBytes.get() / 2);
							if (T_Log.debug) {
								StringBuilder sb = new StringBuilder();
								sb.append("===== Task Memory Statistics =====\n"); //$NON-NLS-1$
								sb.append(taskName + ": Memory Usage Variables Halved: Total Executions: " + this.executionCount.get()); //$NON-NLS-1$
								sb.append(taskName + ": Memory Usage Variables Halved: Total Memory Usage MB: " + this.totalAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
								sb.append(taskName + ": Memory Usage Minimum MB: " + this.minimumAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
								sb.append(taskName + ": Memory Usage Maximum MB: " + this.maximumAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
								sb.append(taskName + ": Memory Usage Average MB: " + this.averageAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
								T_Log.log(sb.toString());
							}
						}
					} finally {
						resourceHalvinglock.set(false);
					}
				}
			} else {
				if (T_Log.debug) {
					StringBuilder sb = new StringBuilder();
					sb.append(taskName + ": Total Executions: " + this.executionCount.get()); //$NON-NLS-1$
					sb.append(taskName + ": Total Memory Usage MB: " + this.totalAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
					sb.append(taskName + ": Memory Usage Minimum MB: " + this.minimumAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
					sb.append(taskName + ": Memory Usage Maximum MB: " + this.maximumAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
					sb.append(taskName + ": Memory Usage Average MB: " + this.averageAllocatedBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
					T_Log.log(sb.toString());
				}
			}
		}

		public long getAverageUsageBytes() {
			long count = this.executionCount.get();
			return count == 0 ? 0 : this.totalAllocatedBytes.get() / count;
		}

		public long getMaximumUsageBytes() {
			return this.maximumAllocatedBytes.get();
		}

		public long getMinimumUsageBytes() {
			long value = this.minimumAllocatedBytes.get();
			return value == Long.MAX_VALUE ? 0 : value;
		}

		public long getExecutionCount() {
			return this.executionCount.get();
		}
	}

	/**
	 * Attempts to reserve memory for a task.
	 *
	 * Returns a TaskHandle if successful. Returns null if insufficient memory is
	 * available.
	 */
	private static TaskHandle tryAcquire(String taskName, long requiredMemoryMB) throws Exception {
		long id = taskIds.incrementAndGet();
		if (id > 1000000000) {
			throw new IllegalStateException(
					"Task ID Space Exhausted"); //$NON-NLS-1$
		}
		long requiredBytes;
		try {
			requiredBytes = Math.multiplyExact(requiredMemoryMB, 1024L * 1024L);
		} catch (ArithmeticException _) {
			requiredBytes = Long.MAX_VALUE;
		}
		if (slowdownRequired) {
			if ((requiredBytes < 0 || requiredBytes > memoryLimitBytes)) {
				return null;
			}
			while (true) {
				long current = reservedMemoryBytes.get();
				if (requiredBytes > memoryLimitBytes - current) {
					return null;
				}
				if (reservedMemoryBytes.compareAndSet(current, current + requiredBytes)) {
					break;
				}
			}
		}
		TaskReservation reservation = new TaskReservation(
				id,
				taskName,
				requiredBytes);
		activeTasks.put(Long.valueOf(id), reservation);
		return new TaskHandle(
				reservation);
	}

	/**
	 * Record task's memory usage.
	 */
	private static void recordTaskUsage(String taskName, long allocatedBytes) {
		HostMemoryManagemant.taskStatistics.computeIfAbsent(taskName, _ -> new TaskStatistics()).recordUsage(taskName, allocatedBytes);
	}

	/**
	 * Releases a task's memory reservation.
	 */
	private static void release(TaskReservation reservation) {
		if (activeTasks.remove(Long.valueOf(reservation.id)) != null) {
			// reservedMemoryBytes.addAndGet(-reservation.memoryBytes);
		}
	}

	/**
	 * Returns the total physical RAM installed on the host.
	 */
	public static long getHostTotalMemoryMB() {
		OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
		return os.getTotalMemorySize() / (1024L * 1024L);
	}

	/**
	 * Returns currently available physical RAM on the host.
	 */
	public static long getHostAvailableMemoryMB() {
		OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
		return os.getFreeMemorySize() / (1024L * 1024L);
	}

	/**
	 * Returns physical RAM currently in use.
	 */
	public static long getHostUsedMemoryMB() {
		return getHostTotalMemoryMB() - getHostAvailableMemoryMB();
	}

	/**
	 * Returns the maximum heap memory available to the JVM.
	 */
	public static long getJvmMaximumMemoryMB() {
		return Runtime.getRuntime().maxMemory() / (1024L * 1024L);
	}

	/**
	 * Returns currently used JVM heap memory.
	 */
	public static long getJvmUsedMemoryMB() {
		Runtime runtime = Runtime.getRuntime();
		return (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L);
	}

	/**
	 * Returns JVM comitted memory.
	 */
	public static long getJvmComittedMemoryMB() {
		Runtime runtime = Runtime.getRuntime();
		return (runtime.totalMemory() / (1024L * 1024L));
	}

	/**
	 * Returns remaining JVM heap capacity.
	 */
	public static long getJvmAvailableMemoryMB() {
		return getJvmMaximumMemoryMB() - getJvmUsedMemoryMB();
	}

	/**
	 * Returns the recommended memory budget in MB, based on host and JVM
	 * availability while preserving the configured safety margin.
	 */
	public static long getRecommendedMemoryBudgetMB() {
		long hostAvailable = getHostAvailableMemoryMB();
		long jvmAvailable = getJvmAvailableMemoryMB();
		long available = Math.max(0L, Math.min(hostAvailable, jvmAvailable));
		double margin = Math.max(0.0, Math.min(1.0, saftyMargin));
		long budget = (long) (available * (1.0 - margin));
		T_Log.log("Host Available Memory MB: " + hostAvailable); //$NON-NLS-1$
		T_Log.log("JVM Available Memory MB: " + jvmAvailable); //$NON-NLS-1$
		T_Log.log("Recommended Memory Budget MB: " + budget); //$NON-NLS-1$
		return budget;
	}

	/**
	 * Returns currently reserved memory.
	 */
	public static long getReservedMemoryMB() {
		return reservedMemoryBytes.get() / (1024L * 1024L);
	}

	/**
	 * Returns remaining memory budget.
	 */
	public static long getAvailableMemoryMB() {
		return (memoryLimitBytes - reservedMemoryBytes.get()) / (1024L * 1024L);
	}

	/**
	 * Returns an integer representing the number of running tasks.
	 */
	public static int getActiveTaskCount() {
		return activeTasks.size();
	}

	/**
	 * Returns a long representing the tasks average memory usage.
	 */
	public static long getAverageTaskUsageMB(String taskName) {
		TaskStatistics statistics = taskStatistics.get(taskName);
		return statistics == null ? 0 : statistics.getAverageUsageBytes() / (1024L * 1024L);
	}

	/**
	 * Returns a long representing the tasks maxiumum memory usage.
	 */
	public static long getMaximumTaskUsageMB(String taskName) {
		TaskStatistics statistics = taskStatistics.get(taskName);
		return statistics == null ? 0 : statistics.getMaximumUsageBytes() / (1024L * 1024L);
	}

	/**
	 * Returns a long representing the tasks miniumum memory usage.
	 */
	public static long getMinimumTaskUsageMB(String taskName) {
		TaskStatistics statistics = taskStatistics.get(taskName);
		return statistics == null ? 0 : statistics.getMinimumUsageBytes() / (1024L * 1024L);
	}

	/**
	 * Returns an integer representing the current amount of running tasks.
	 */
	public static int getTaskCount() {
		return HostMemoryManagemant.taskStatistics.size();
	}

	/**
	 * Returns a map containing all TaskStatistics objects labeled by task name.
	 */
	public static Map<String, TaskStatistics> getTaskStatistics() {
		return Map.copyOf(HostMemoryManagemant.taskStatistics);
	}

	@FunctionalInterface
	public interface TaskAction<T> {
		T executeAndReturn(TaskHandle handle) throws Exception;

		default void execute(TaskHandle taskHandle) throws Exception {
			executeAndReturn(taskHandle);
		}
	}

	/**
	 * Execute a task and track its memory usage statistics.
	 * 
	 * @param <T>
	 */
	public static <T> void execute(String taskName, final TaskAction<T> action) throws Exception {
		executeAndReturnResult(taskName, -1, action);
	}

	/**
	 * Execute a task and track its memory usage statistics.
	 * 
	 * @param <T>
	 * 
	 */
	public static <T> void execute(String taskName, long memoryAllocationOverride, final TaskAction<T> action) throws Exception {
		executeAndReturnResult(taskName, memoryAllocationOverride, action);
	}

	/**
	 * Execute a task and track its memory usage statistics.
	 * 
	 * @param <T>
	 */
	public static <T> TaskResult<T> executeAndReturnResult(String taskName, long memoryAllocationOverride, final TaskAction<T> action) throws Exception {
		GCMonitor.start();
		if (autoRefreshMemoryLimits.get()) {
			refreshMemoryBudgetIfRequired();
		}
		long reserve = memoryAllocationOverride > -1 ? memoryAllocationOverride : getAverageTaskUsageMB(taskName);
		if (reserve > 0) {
			long remaining = memoryLimitBytes - reservedMemoryBytes.get();
			long margin = (long) Math.max(0.0, Math.min(1.0, saftyMargin));
			reserve = (long) Math.min(remaining, (reserve * (1.0 - margin)));
		}
		T_Log.log("Requested Memory MB: " + reserve); //$NON-NLS-1$
		T_Log.log("Reserved Memory MB: " + reservedMemoryBytes.get() / (1024L * 1024L)); //$NON-NLS-1$
		try (TaskHandle handle = tryAcquire(taskName, reserve)) {
			if (handle == null) {
				throw new SlowdownNeededException(
						taskName); // $NON-NLS-1$
			}
			handle.registerThread(Thread.currentThread());
			try {
				return new TaskResult<>(
						action.executeAndReturn(handle),
						handle);
			} finally {
				handle.unregisterThread(Thread.currentThread());
				long allocatedBytes = handle.getTotalAllocatedBytes();
				recordTaskUsage(taskName, allocatedBytes);
				if (totalMemoryUsage.get() > 0.75 * Long.MAX_VALUE) {
					if (resourceHalvinglock.compareAndSet(false, true)) {
						try {
							if (totalMemoryUsage.get() > 0.75 * Long.MAX_VALUE) {
								totalCompletedTasks.set(totalCompletedTasks.get() / 2);
								totalMemoryUsage.set(totalMemoryUsage.get() / 2);
								T_Log.log("Memory Usage Variables Halved: Total Net Executed Tasks: " + totalCompletedTasks.get()); //$NON-NLS-1$
								T_Log.log("Memory Usage Variables Halved: Total Net JVM Memory Usage MB: " + totalMemoryUsage.get() / (1024L * 1024L)); //$NON-NLS-1$
							}
						} finally {
							resourceHalvinglock.set(false);
						}
					}
				} else {
					T_Log.log(taskName + " Allocated To Task MB: " + allocatedBytes / (1024L * 1024L)); //$NON-NLS-1$
					T_Log.log("Total Net Executed Tasks: " + totalCompletedTasks.get()); //$NON-NLS-1$
					T_Log.log("Total Net JVM Memory Usage MB: " + totalMemoryUsage.get() / (1024L * 1024L)); //$NON-NLS-1$
				}
			}
		}
	}

	public static class SlowdownNeededException extends IllegalStateException {
		private static final long serialVersionUID = 1L;

		public SlowdownNeededException(String taskName) {
			super(
					"Insufficient Resources For Task: " + taskName); //$NON-NLS-1$
		}
	}

	/**
	 * Refresh memory limits if after refresh time.
	 */
	private static void refreshMemoryBudgetIfRequired() {
		long now = System.currentTimeMillis();
		if (refreshRate > 0) {
			if (now - lastMemoryCheckTimestamp < refreshRate) {
				return;
			}
			synchronized (memoryCheckLock) {
				printStatus();
				now = System.currentTimeMillis();
				if (now - lastMemoryCheckTimestamp >= refreshRate) {
					long recommendedMB = getRecommendedMemoryBudgetMB();
					memoryLimitBytes = recommendedMB * 1024L * 1024L;
					lastMemoryCheckTimestamp = System.currentTimeMillis();
				}
			}
		}
	}

	/**
	 * Returns a string representing the current memory statistics.
	 */
	public static void printStatus() {
		StringBuilder sb = new StringBuilder();
		sb.append("===== Host Memory And JVM Statistics =====\n"); //$NON-NLS-1$
		sb.append("Host Total Memory: ").append(getHostTotalMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("Host Available Memory: ").append(getHostAvailableMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("Host Used Memory: ").append(getHostUsedMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("=================================\n"); //$NON-NLS-1$
		sb.append("JVM Maximum Memory: ").append(getJvmMaximumMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("JVM Used Memory: ").append(getJvmUsedMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("JVM Available Memory: ").append(getJvmAvailableMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("=================================\n"); //$NON-NLS-1$
		sb.append("Task Memory Budget: ").append(getRecommendedMemoryBudgetMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("Reserved Memory: ").append(getReservedMemoryMB()).append(" MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("Active Tasks: ").append(getActiveTaskCount()).append("\n"); //$NON-NLS-1$ //$NON-NLS-2$
		sb.append("=================================\n"); //$NON-NLS-1$
		sb.append("Total Executed Tasks: " + totalCompletedTasks.get()); //$NON-NLS-1$
		sb.append("Total Memory Used MB: " + totalMemoryUsage.get() / (1024L * 1024L)); //$NON-NLS-1$
		sb.append("================================="); //$NON-NLS-1$
		T_Log.log(sb.toString());
	}

	public final class GCMonitor {
		// Configurable thresholds
		private static final double HIGH_HEAP_USAGE = 0.85;
		private static final double CRITICAL_HEAP_USAGE = 0.90;
		private static final long HIGH_GC_TIME_MS = 500;
		private static final int HIGH_GC_COUNT = 5;
		private static final AtomicBoolean STARTED = new AtomicBoolean(
				false);
		private static final Object LOCK = new Object();
		private static ScheduledExecutorService SCHEDULER = null;
		private static final Map<NotificationEmitter, NotificationListener> REGISTERED_LISTENERS = new ConcurrentHashMap<>();
		// Current window counters
		private static long currentCount;
		private static long currentTotalTime;
		private static long currentMaxTime;
		private static String lastGcName = "None"; //$NON-NLS-1$
		private static String lastGcCause = "None"; //$NON-NLS-1$
		// Last two completed windows
		private static volatile WindowStats latestWindow = WindowStats.empty();
		private static volatile WindowStats previousWindow = WindowStats.empty();

		public static final class WindowStats {
			public final long count;
			public final long totalGcTimeMs;
			public final long maxGcTimeMs;
			@SuppressWarnings("hiding")
			public final String lastGcName;
			@SuppressWarnings("hiding")
			public final String lastGcCause;

			private WindowStats(long count, long totalGcTimeMs, long maxGcTimeMs, String lastGcName, String lastGcCause) {
				this.count = count;
				this.totalGcTimeMs = totalGcTimeMs;
				this.maxGcTimeMs = maxGcTimeMs;
				this.lastGcName = lastGcName;
				this.lastGcCause = lastGcCause;
			}

			private static WindowStats empty() {
				return new WindowStats(
						0,
						0,
						0,
						"None", //$NON-NLS-1$
						"None" //$NON-NLS-1$
				);
			}

			public double averageGcTimeMs() {
				return this.count == 0 ? 0 : (double) this.totalGcTimeMs / this.count;
			}

			@Override
			public String toString() {
				return "WindowStats{" + //$NON-NLS-1$
						"count=" + this.count + //$NON-NLS-1$
						", totalGcTimeMs=" + this.totalGcTimeMs + //$NON-NLS-1$
						", maxGcTimeMs=" + this.maxGcTimeMs + //$NON-NLS-1$
						", averageGcTimeMs=" + averageGcTimeMs() + //$NON-NLS-1$
						", lastGcName='" + this.lastGcName + '\'' + //$NON-NLS-1$
						", lastGcCause='" + this.lastGcCause + '\'' + //$NON-NLS-1$
						'}';
			}
		}

		public static void start() {
			if (!STARTED.compareAndSet(false, true)) {
				return;
			}
			SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
				final Thread t = new Thread(
						r,
						"GC-Statistics"); //$NON-NLS-1$
				t.setDaemon(true);
				t.setUncaughtExceptionHandler((_, e) -> T_Log.log("Uncaught GC Scheduler Exception", e)); //$NON-NLS-1$
				return t;
			});
			int registered = 0;
			for (GarbageCollectorMXBean gc : ManagementFactory.getPlatformMXBeans(GarbageCollectorMXBean.class)) {
				if (!(gc instanceof NotificationEmitter)) {
					continue;
				}
				NotificationEmitter emitter = (NotificationEmitter) gc;
				NotificationListener listener = (notification, _) -> {
					if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
						return;
					}
					try {
						processGCEvent(notification);
					} catch (Exception e) {
						T_Log.log("GC Event Processing Error: ", e //$NON-NLS-1$
						);
					}
				};
				try {
					emitter.addNotificationListener(listener, null, null);
					REGISTERED_LISTENERS.put(emitter, listener);
					registered++;
					T_Log.log("GC Listener Registered: " + gc.getName() //$NON-NLS-1$
					);
				} catch (Exception e) {
					T_Log.log("Unable To Register GC Listener: " //$NON-NLS-1$
							+ gc.getName(), e);
				}
			}
			if (registered == 0) {
				T_Log.log("No GC Notification Listeners Registered." //$NON-NLS-1$
				);
			}
			// Rotate statistics at refresh rate
			SCHEDULER.scheduleAtFixedRate(GCMonitor::rotateWindow, refreshRate, refreshRate, TimeUnit.MILLISECONDS);
			T_Log.log("GC Monitoring Started."); //$NON-NLS-1$
		}

		private static void processGCEvent(Notification notification) {
			T_Log.log("GC EVENT RECEIVED: " + notification.getType()); //$NON-NLS-1$
			GarbageCollectionNotificationInfo info = GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
			GcInfo gcInfo = info.getGcInfo();
			synchronized (LOCK) {
				currentCount++;
				currentTotalTime += gcInfo.getDuration();
				currentMaxTime = Math.max(currentMaxTime, gcInfo.getDuration());
				lastGcName = info.getGcName();
				lastGcCause = info.getGcCause();
			}
		}

		private static void rotateWindow() {
			synchronized (LOCK) {
				WindowStats completed = new WindowStats(
						currentCount,
						currentTotalTime,
						currentMaxTime,
						lastGcName,
						lastGcCause);
				previousWindow = latestWindow;
				latestWindow = completed;
				// Reset counters for next window
				currentCount = 0;
				currentTotalTime = 0;
				currentMaxTime = 0;
				lastGcName = "None"; //$NON-NLS-1$
				lastGcCause = "None"; //$NON-NLS-1$
				// rotate then auto update usage report
				MemoryUsage usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
				reportUsage(usage);
			}
		}

		/**
		 * Report current heap memory and garbage colleaction statistics.
		 * 
		 * @param usage
		 * 
		 * 
		 */
		public static void reportUsage(MemoryUsage usage) {
			if (usage == null) {
				return;
			}
			long used = usage.getUsed();
			long committed = usage.getCommitted();
			long max = usage.getMax();
			double heapUsage = max > 0 ? (double) used / max : -1;
			WindowStats current = latestWindow;
			WindowStats previous = previousWindow;
			boolean highMemory = heapUsage >= HIGH_HEAP_USAGE;
			boolean criticalMemory = heapUsage >= CRITICAL_HEAP_USAGE;
			boolean highGCActivity = current.totalGcTimeMs >= HIGH_GC_TIME_MS || current.count >= HIGH_GC_COUNT;
			boolean gcGettingWorse = current.totalGcTimeMs > (previous.totalGcTimeMs * 1.5) && current.totalGcTimeMs > (HIGH_GC_TIME_MS / 5);
			boolean slowdown = criticalMemory || (highMemory && highGCActivity) || (heapUsage >= HIGH_HEAP_USAGE && gcGettingWorse);
			slowdownRequired = slowdown;
			printStatus(used, committed, max, heapUsage, current, previous);
		}

		/**
		 * Returns a string representing the current heap memory and garbage colleaction
		 * statistics.
		 * 
		 * @param used
		 * @param committed
		 * @param max
		 * @param heapUsage
		 * @param current
		 * @param previous
		 */
		public static void printStatus(long used, long committed, long max, double heapUsage, WindowStats current, WindowStats previous) {
			StringBuilder sb = new StringBuilder();
			sb.append("========== JVM USAGE And Garbage Collection ==========\n"); //$NON-NLS-1$
			sb.append("Heap Used: " + used / (1024 * 1024) + " MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
			sb.append("Heap Committed: " + committed / (1024 * 1024) + " MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
			sb.append("Heap Max: " + max / (1024 * 1024) + " MB\n"); //$NON-NLS-1$ //$NON-NLS-2$
			sb.append("=================================\n"); //$NON-NLS-1$
			sb.append("Heap Usage: " //$NON-NLS-1$
					+ (heapUsage >= 0 ? String.format("%.2f%%", Double.valueOf(heapUsage * 100)) //$NON-NLS-1$
							: "Unknown") + "\n"); //$NON-NLS-1$ //$NON-NLS-2$
			sb.append("GC Events (Last " + refreshRate + "MS): " + current.count + "\n" //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			);
			sb.append("GC Total Time (Last " + refreshRate + "MS): " //$NON-NLS-1$ //$NON-NLS-2$
					+ current.totalGcTimeMs + " MS\n" //$NON-NLS-1$
			);
			sb.append("GC Average Duration: " //$NON-NLS-1$
					+ current.averageGcTimeMs() + " MS\n" //$NON-NLS-1$
			);
			sb.append("Previous GC Time: " //$NON-NLS-1$
					+ previous.totalGcTimeMs + " MS\n" //$NON-NLS-1$
			);
			sb.append("Slowdown Required: " + slowdownRequired + "\n" //$NON-NLS-1$ //$NON-NLS-2$
			);
			sb.append("================================="); //$NON-NLS-1$
			T_Log.log(sb.toString());
		}

		public static synchronized void shutdown() {
			if (!STARTED.get()) {
				return;
			}
			T_Log.log("Shutting Down GC Monitoring..."); //$NON-NLS-1$
			// 1. Stop accepting new scheduled executions
			SCHEDULER.shutdownNow();
			// 2. Unregister every GC notification listener
			for (Map.Entry<NotificationEmitter, NotificationListener> entry : REGISTERED_LISTENERS.entrySet()) {
				try {
					entry.getKey().removeNotificationListener(entry.getValue());
				} catch (ListenerNotFoundException ignored) {
					T_Log.log("Already Removed GC Listener: ", ignored, true); //$NON-NLS-1$
				} catch (Exception e) {
					T_Log.log("Failed To Remove GC Listener: ", e //$NON-NLS-1$
					);
				}
			}
			// 3. Clear listener references
			REGISTERED_LISTENERS.clear();
			// 4. Wait for scheduler termination
			try {
				if (!SCHEDULER.awaitTermination(5, TimeUnit.SECONDS)) {
					T_Log.log("GC Scheduler Did Not Terminate In Time." //$NON-NLS-1$
					);
				}
			} catch (InterruptedException _) {
				Thread.currentThread().interrupt();
			}
			// 5. Reset monitoring state
			slowdownRequired = false;
			synchronized (LOCK) {
				currentCount = 0;
				currentTotalTime = 0;
				currentMaxTime = 0;
				latestWindow = WindowStats.empty();
				previousWindow = WindowStats.empty();
			}
			STARTED.set(false);
			T_Log.log("GC Monitoring Completely Stopped."); //$NON-NLS-1$
		}
	}
}
