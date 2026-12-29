// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import cats.effect.{Async, Resource, Sync}
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import xyz.kd5ujc.scarab.node.StallDiagnostics
import org.slf4j.{ILoggerFactory, IMarkerFactory, Logger, Marker}
import org.slf4j.event.Level
import org.slf4j.helpers.{BasicMarkerFactory, LegacyAbstractLogger, MessageFormatter, NOPMDCAdapter}
import org.slf4j.spi.{MDCAdapter, SLF4JServiceProvider}

/** The libraries' logs (http4s, fs2, through SLF4J) as [[NodeEvent.Library]] lines in the node's
  * log, namespace `Library.Slf4j`, with the SLF4J level as the severity.
  *
  * SLF4J finds its backend through a static `LoggerFactory`, so the route from the libraries to the
  * [[Log]] has to be reachable from static code: it is this one [[LibraryRoute]], which
  * [[LogRouter.resource]] opens while its log is open. It is the only global state of the log
  * beside the process's own streams ([[StandardStream]]), and the cats-effect runtime's starvation
  * warning takes the same route ([[report]]); the node itself is given its `Log` through `using`.
  * Without a route (before the log is open, after it is closed, in a tool or a test that has none)
  * a library's warnings and errors go to stderr as text and the rest is dropped; the runtime's
  * warning waits for stderr only for a bound.
  */
object LibraryLogs:
  private val route = new LibraryRoute

  /** Route the libraries' lines to `log` while the resource is open; `enabled` says which
    * severities any sink lets through, so that SLF4J does not format a line nobody keeps.
    */
  def install[F[_]: Async](log: Log[F], enabled: Severity => Boolean): Resource[F, Unit] =
    Dispatcher.sequential[F](await = true).flatMap { dispatcher =>
      route.open(enabled, bridge(dispatcher, log))
    }

  /** The route of the libraries' lines to `log`. A kept site of EFF-5's one bridge: SLF4J calls its
    * logger on the library's own thread, outside `F`, and takes nothing back, so the route hands
    * each event to the dispatcher, which [[install]]'s resource owns and waits for on release. The
    * event's line is made there, not on the library's thread: only the submission is under the
    * route's monitor.
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.SystemTimeAndUnsafeRun"))
  private def bridge[F[_]: Sync](dispatcher: Dispatcher[F], log: Log[F]): NodeEvent => Unit =
    event => dispatcher.unsafeRunAndForget(Sync[F].defer(log.emit(event)))

  private def fallback(severity: Severity): Boolean = severity.ordinal >= Severity.Warning.ordinal

  private[log] def enabled(severity: Severity): Boolean =
    route.enabled(severity).getOrElse(fallback(severity))

  /** A library's line, on the library's own thread: to the log while it is open, otherwise, at
    * Warning and above, its text to stderr (with control, Unicode format and separator characters
    * escaped through [[Render.humanValue]]).
    */
  private[log] def log(event: NodeEvent.Library): Unit =
    logged(event, StandardStream.errorln)

  /** [[log]], with `stderr` for the text when no log is open. */
  private[log] def logged(event: NodeEvent.Library, stderr: String => Unit): Unit =
    if !route.emit(event) && fallback(event.severity) then
      val logger = Option(event.logger).fold("null")(Render.humanValue)
      val message = Option(event.message).fold("null")(Render.humanValue)
      stderr(s"[$logger](${event.severity}) $message")

  /** How long a line with no log waits for stderr: the bound of the log's summary at its closing.
    */
  private val Unrouted = 1.second

  /** An event from the node's runtime, which has no `Log` of its own (the cats-effect runtime's
    * starvation check, through `IOApp.onCpuStarvationWarn`): to the log while it is open,
    * otherwise, at Warning and above, `text` to stderr (escaped through [[Render.humanValue]]),
    * waited for at most a second and then abandoned, never cancelled or joined, as the log's own
    * summary is (ADR 0028). The runtime waits for the fiber that reports it before the process can
    * exit, so it never waits for a stderr nobody reads.
    */
  def report[F[_]: Async](event: NodeEvent, severity: Severity, text: String): F[Unit] =
    reported(event, severity, text, t => Sync[F].blocking(StandardStream.errorln(t)))

  /** [[report]], with `stderr` for the text when no log is open. */
  private[log] def reported[F[_]: Async](
      event: NodeEvent,
      severity: Severity,
      text: String,
      stderr: String => F[Unit]
  ): F[Unit] =
    Sync[F]
      .delay(route.emit(event))
      .flatMap(routed =>
        StallDiagnostics
          .bounded(Unrouted)(
            Sync[F].delay(Option(text).fold("null")(Render.humanValue)).flatMap(stderr)
          )
          .whenA(!routed && fallback(severity))
      )

  def severity(level: Level): Severity = level match
    case Level.ERROR => Severity.Error
    case Level.WARN  => Severity.Warning
    case Level.INFO  => Severity.Info
    case Level.DEBUG => Severity.Debug
    case Level.TRACE => Severity.Debug

/** The way to a log while it is open. An event is handed on, or the way is closed, one at a time:
  * once [[open]]'s release has closed it, no thread is on its way to the log any more, so what the
  * log is reached through ([[LibraryLogs.install]]'s dispatcher, which refuses what comes after its
  * own release) can be released in its turn.
  */
private[log] final class LibraryRoute:
  private final case class Way(enabled: Severity => Boolean, emit: NodeEvent => Unit)

  private val way = new AtomicReference[Option[Way]](None)

  /** `emit`, which must not wait, for the life of the resource. */
  def open[F[_]: Sync](
      enabled: Severity => Boolean,
      emit: NodeEvent => Unit
  ): Resource[F, Unit] =
    def turned(to: Option[Way]): F[Unit] = Sync[F].delay(synchronized(way.set(to)))
    Resource.make(turned(Some(Way(enabled, emit))))(_ => turned(None))

  /** What the log says of `severity`, if it is open. */
  def enabled(severity: Severity): Option[Boolean] = way.get.map(_.enabled(severity))

  /** Whether the log was open, and `event` so handed to it. */
  def emit(event: NodeEvent): Boolean = synchronized {
    way.get.map(_.emit(event)).isDefined
  }

/** One SLF4J logger: a line per call, through [[LibraryLogs]]. */
private[log] final class LibraryLogger(loggerName: String) extends LegacyAbstractLogger:
  name = loggerName

  private def on(level: Level) = LibraryLogs.enabled(LibraryLogs.severity(level))
  def isTraceEnabled: Boolean = on(Level.TRACE)
  def isDebugEnabled: Boolean = on(Level.DEBUG)
  def isInfoEnabled: Boolean = on(Level.INFO)
  def isWarnEnabled: Boolean = on(Level.WARN)
  def isErrorEnabled: Boolean = on(Level.ERROR)

  protected def getFullyQualifiedCallerName: String = classOf[LibraryLogger].getName

  protected def handleNormalizedLoggingCall(
      level: Level,
      marker: Marker,
      pattern: String,
      arguments: Array[Object],
      thrown: Throwable
  ): Unit =
    LibraryLogs.log(
      NodeEvent.Library(
        loggerName,
        LibraryLogs.severity(level),
        MessageFormatter.basicArrayFormat(pattern, arguments),
        Option(thrown).map(_.toString)
      )
    )

/** The SLF4J 2 backend of the node, found by `ServiceLoader`
  * (`META-INF/services/org.slf4j.spi.SLF4JServiceProvider`).
  */
final class LibraryLogsProvider extends SLF4JServiceProvider:
  private val markers = new BasicMarkerFactory
  private val mdc = new NOPMDCAdapter
  private val loggers: ILoggerFactory = (name: String) => (new LibraryLogger(name): Logger)

  def getLoggerFactory: ILoggerFactory = loggers
  def getMarkerFactory: IMarkerFactory = markers
  def getMDCAdapter: MDCAdapter = mdc
  def getRequestedApiVersion: String = "2.0.99"
  def initialize(): Unit = ()
