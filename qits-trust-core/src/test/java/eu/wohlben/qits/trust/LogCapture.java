package eu.wohlben.qits.trust;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** The records one class logs, captured through JUL as qits-telemetry-core's tests do. */
final class LogCapture extends Handler implements AutoCloseable {

  final List<LogRecord> records = new CopyOnWriteArrayList<>();
  private final Logger logger;

  LogCapture(Class<?> type) {
    logger = Logger.getLogger(type.getName());
    logger.addHandler(this);
  }

  List<String> warns() {
    return records.stream()
        .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
        .map(LogCapture::formatted)
        .toList();
  }

  List<String> infos() {
    return records.stream()
        .filter(r -> r.getLevel().intValue() == Level.INFO.intValue())
        .map(LogCapture::formatted)
        .toList();
  }

  private static String formatted(LogRecord record) {
    Object[] params = record.getParameters();
    return params == null || params.length == 0
        ? record.getMessage()
        : String.format(record.getMessage(), params);
  }

  @Override
  public void publish(LogRecord record) {
    records.add(record);
  }

  @Override
  public void flush() {}

  @Override
  public void close() {
    logger.removeHandler(this);
  }
}
