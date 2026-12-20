package org.thoughtcrime.securesms.logging

import android.app.Application
import android.os.Looper
import org.signal.core.util.logging.Log
import org.signal.core.util.logging.Scrubber
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.LogDatabase
import org.thoughtcrime.securesms.database.model.LogEntry
import org.thoughtcrime.securesms.logging.PersistentLogger.LogRequest
import org.thoughtcrime.securesms.logging.PersistentLogger.WriteThread
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * A logger that will persist log entries in [LogDatabase].
 *
 * We log everywhere, and we never want it to slow down the app, so performance is critical here.
 * This class takes special care to do as little as possible on the main thread, instead letting the background thread do the work.
 *
 * The process looks something like:
 * - Main thread creates a [LogRequest] object and puts it in a queue
 * - The [WriteThread] constantly pulls from that queue, formats the logs, and writes them to the database.
 */
class PersistentLogger private constructor(application: Application) : Log.Logger() {

  companion object {
    private const val LOG_V = "V"
    private const val LOG_D = "D"
    private const val LOG_I = "I"
    private const val LOG_W = "W"
    private const val LOG_E = "E"

    @Volatile
    private var instance: PersistentLogger? = null

    @JvmStatic
    fun getInstance(application: Application): PersistentLogger {
      if (instance == null) {
        synchronized(PersistentLogger::class.java) {
          if (instance == null) {
            instance = PersistentLogger(application)
          }
        }
      }

      return requireNotNull(instance)
    }
  }

  private val logEntries = LogRequests<LogRequest>()
  private val logDatabase = LogDatabase.getInstance(application)
  private val cachedThreadString: ThreadLocal<String> = ThreadLocal()

  init {
    WriteThread(logEntries, logDatabase).apply {
      priority = Thread.MIN_PRIORITY
    }.start()
  }

  override fun v(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
    write(LOG_V, tag, message, t, keepLonger)
  }

  override fun d(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
    write(LOG_D, tag, message, t, keepLonger)
  }

  override fun i(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
    write(LOG_I, tag, message, t, keepLonger)
  }

  override fun w(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
    write(LOG_W, tag, message, t, keepLonger)
  }

  override fun e(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
    write(LOG_E, tag, message, t, keepLonger)
  }

  override fun flush() {
    logEntries.blockForFlushed()
  }

  private fun write(level: String, tag: String?, message: String?, t: Throwable?, keepLonger: Boolean) {
    logEntries.add(LogRequest(level, tag ?: "null", message, System.currentTimeMillis(), getThreadString(), t, keepLonger))
  }

  private fun getThreadString(): String {
    var threadString = cachedThreadString.get()

    if (cachedThreadString.get() == null) {
      threadString = if (Looper.myLooper() == Looper.getMainLooper()) {
        "main "
      } else {
        String.format("%-5s", Thread.currentThread().id)
      }

      cachedThreadString.set(threadString)
    }

    return threadString!!
  }

  private data class LogRequest(
    val level: String,
    val tag: String,
    val message: String?,
    val createTime: Long,
    val threadString: String,
    val throwable: Throwable?,
    val keepLonger: Boolean
  )

  private class WriteThread(
    private val requests: LogRequests<LogRequest>,
    private val db: LogDatabase
  ) : Thread("signal-logger") {

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS zzz", Locale.US)

    override fun run() {
      try {
        var buffer = ArrayDeque<LogRequest>()
        while (true) {
          buffer = requests.blockForRequests(buffer)
          val now = System.currentTimeMillis()
          val entries = buffer.asSequence().flatMap { requestToEntries(it) }
          val dropped = requests.droppedBeforeBatch
          if (dropped > 0) {
            // Write directly so reporting an overflow can't feed the queue again.
            val warning = LogRequest(LOG_W, "PersistentLogger", "Dropped $dropped queued log entries while the writer was busy.", now, id.toString(), null, false)
            db.logs.insert(requestToEntries(warning).asSequence() + entries, now)
          } else {
            db.logs.insert(entries, now)
          }
          buffer.clear()
          requests.notifyFlushed()
        }
      } finally {
        // Runs before the uncaught exception handler, even if a database write failed.
        requests.writerStopped()
      }
    }

    fun requestToEntries(request: LogRequest): List<LogEntry> {
      val out = mutableListOf<LogEntry>()

      val createDate = Date(request.createTime)

      out.add(
        LogEntry(
          createdAt = request.createTime,
          keepLonger = request.keepLonger,
          body = formatBody(request.threadString, createDate, request.level, request.tag, request.message)
        )
      )

      if (request.throwable != null) {
        val outputStream = ByteArrayOutputStream()
        request.throwable.printStackTrace(PrintStream(outputStream))

        val trace = String(outputStream.toByteArray())
        val lines = trace.split("\\n".toRegex()).toTypedArray()

        val entries = lines.map { line ->
          LogEntry(
            createdAt = request.createTime,
            keepLonger = request.keepLonger,
            body = formatBody(request.threadString, createDate, request.level, request.tag, line)
          )
        }

        out.addAll(entries)
      }

      return out
    }

    fun formatBody(threadString: String, date: Date, level: String, tag: String, message: String?): String {
      return "[${BuildConfig.VERSION_NAME}] [$threadString] ${dateFormat.format(date)} $level $tag: ${Scrubber.scrub(message ?: "")}"
    }
  }

  internal class LogRequests<T>(private val capacity: Int = 4096) {
    private val lock = Object()
    private var logs = ArrayDeque<T>()
    private var stopped = false
    private var submitted = 0L
    private var writing = 0L
    private var flushed = 0L
    var droppedBeforeBatch = 0L
      private set

    fun add(entry: T) {
      synchronized(lock) {
        if (stopped) return
        // A stalled database must not retain an unbounded history of messages and throwables.
        if (logs.size == capacity) logs.removeFirst()
        logs.addLast(entry)
        submitted++
        if (logs.size == 1) lock.notifyAll()
      }
    }

    /**
     * Blocks until requests are available. When they are, returns all pending requests and swaps `swapBuffer` with the internal storage for future requests.
     *
     * Note: This method gets hit a *lot*, which is why we're using a pair of buffers instead of spamming out new lists every time.
     * `swapBuffer` should already be empty upon entry to this method.
     */
    fun blockForRequests(swapBuffer: ArrayDeque<T>): ArrayDeque<T> {
      synchronized(lock) {
        while (logs.isEmpty()) {
          lock.wait()
        }

        val result = logs
        logs = swapBuffer
        droppedBeforeBatch = submitted - flushed - result.size
        writing = submitted
        return result
      }
    }

    /** Wait only for requests queued at entry, even if other threads keep logging. */
    fun blockForFlushed(timeoutMillis: Long = 1000): Boolean {
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
      synchronized(lock) {
        val target = submitted
        while (!stopped && flushed < target) {
          val remaining = deadline - System.nanoTime()
          if (remaining <= 0) return false
          try {
            TimeUnit.NANOSECONDS.timedWait(lock, remaining)
          } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
          }
        }
        return flushed >= target
      }
    }

    fun notifyFlushed() {
      synchronized(lock) {
        flushed = writing
        lock.notifyAll()
      }
    }

    fun writerStopped() {
      synchronized(lock) {
        stopped = true
        logs.clear()
        lock.notifyAll()
      }
    }
  }
}
