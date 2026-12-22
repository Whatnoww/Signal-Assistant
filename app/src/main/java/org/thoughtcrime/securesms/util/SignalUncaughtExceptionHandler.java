package org.thoughtcrime.securesms.util;

import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.database.sqlite.SQLiteException;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import org.signal.core.util.ExceptionUtil;
import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.database.LogDatabase;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.messages.ConnectionCooldown;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;

import io.reactivex.rxjava3.exceptions.OnErrorNotImplementedException;

public class SignalUncaughtExceptionHandler implements Thread.UncaughtExceptionHandler {

  private static final String TAG = Log.tag(SignalUncaughtExceptionHandler.class);
  private static final long CRASH_REPORT_TIMEOUT_MS = 2_000;

  private final Thread.UncaughtExceptionHandler originalHandler;

  public SignalUncaughtExceptionHandler(@NonNull Thread.UncaughtExceptionHandler originalHandler) {
    this.originalHandler = originalHandler;
  }

  @Override
  public void uncaughtException(@NonNull Thread t, @NonNull Throwable e) {
    try {
      // The logger itself may be the failing thread. Avoid allocating even a stack trace on OOM.
      if (!causedByOutOfMemory(e)) {
        // Seeing weird situations where SSLExceptions aren't being caught as IOExceptions
        if (e instanceof SSLException) {
          if (e instanceof IOException) {
            Log.w(TAG, "Uncaught SSLException! It *is* an IOException!", e);
          } else {
            Log.w(TAG, "Uncaught SSLException! It is *not* an IOException!", e);
          }
          return;
        }

        if (e instanceof OnErrorNotImplementedException && e.getCause() != null) {
          e = e.getCause();
        }

        reportWithTimeout(e);
        ExceptionUtil.joinStackTraceAndMessage(e);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (Throwable ignored) {
      // Even if reporting fails or runs out of memory, let Android handle the original crash.
    }
    originalHandler.uncaughtException(t, e);
  }

  private static boolean causedByOutOfMemory(@NonNull Throwable error) {
    // Bound the walk in case of cycles in a wrapped exception.
    for (int depth = 0; error != null && depth < 32; depth++, error = error.getCause()) {
      if (error instanceof OutOfMemoryError) {
        return true;
      }
    }
    return false;
  }

  private void reportWithTimeout(@NonNull Throwable error) throws Exception {
    // A crashed thread may hold a database lock or be one of the writers we're flushing.
    // Give all crash persistence a single deadline, including opening the log database.
    FutureTask<Void> report = new FutureTask<>(() -> {
      reportCrash(error);
      return null;
    });
    Thread worker = new Thread(report, "signal-crash-reporter");
    worker.setDaemon(true);
    worker.start();
    try {
      report.get(CRASH_REPORT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } finally {
      report.cancel(true);
    }
  }

  @VisibleForTesting
  void reportCrash(@NonNull Throwable e) {
    if (e instanceof SQLiteDatabaseCorruptException) {
      if (e.getMessage() != null && e.getMessage().contains("message_fts")) {
        Log.w(TAG, "FTS corrupted! Resetting FTS index.");
        SignalDatabase.messageSearch().fullyResetTables();
      } else {
        Log.w(TAG, "Some non-FTS related corruption?");
      }
    }

    if (e instanceof SQLiteException && e.getMessage() != null) {
      if (e.getMessage().contains("invalid fts5 file format")) {
        Log.w(TAG, "FTS in invalid state! Resetting FTS index.");
        SignalDatabase.messageSearch().fullyResetTables();
      } else if (e.getMessage().contains("no such table: message_fts")) {
        Log.w(TAG, "FTS table not found! Resetting FTS index.");
        SignalDatabase.messageSearch().fullyResetTables();
      }
    }

    String exceptionName = e.getClass().getCanonicalName();
    if (exceptionName == null) {
      exceptionName = e.getClass().getName();
    }

    Log.e(TAG, "", e, true);
    try {
      ConnectionCooldown.recordCrashOrConnectionFailure();
    } catch (Throwable recordError) {
      Log.w(TAG, "Failed to record crash.", recordError);
    }
    LogDatabase.getInstance(AppDependencies.getApplication()).crashes().saveCrash(System.currentTimeMillis(), exceptionName, e.getMessage(), ExceptionUtil.convertThrowableToString(e));
    SignalStore.blockUntilAllWritesFinished();
    Log.blockUntilAllWritesFinished();
    AppDependencies.getJobManager().flush();
  }
}
