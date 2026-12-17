package logging

import scala.util.matching.Regex

/** Last line of defense for log output (console and the Web UI log buffer): masks credentials that a URL or an
  * exception message could carry even though callers already redact what they log.
  *
  *   - secret query parameters (`X-Plex-Token`, `apikey`, `api_key`, `token`, `access_token`, `password`)
  *   - user info in URLs (`https://user:password@host`)
  *   - Plex RSS feed ids (`https://rss.plex.tv/<id>`) and Telegram bot tokens (`/bot<token>/`)
  */
object LogSanitizer {

  private val Mask = "REDACTED"

  private val Rules: List[(Regex, Regex.Match => String)] = List(
    """(?i)([?&](?:x-plex-token|apikey|api_key|token|access_token|password)=)[^&\s"'#<>]+""".r -> (m => m.group(1) + Mask),
    """(?i)\b([a-z][a-z0-9+.-]*://)[^/\s@"'<>]+@""".r                                         -> (m => m.group(1) + Mask + "@"),
    """(?i)(rss\.plex\.tv/)[^\s/?#"'<>]+""".r                                                 -> (m => m.group(1) + Mask),
    """(?i)(/bot)\d+:[A-Za-z0-9_-]+""".r                                                       -> (m => m.group(1) + Mask)
  )

  def apply(message: String): String =
    if (message == null || message.isEmpty) message
    else Rules.foldLeft(message) { case (acc, (regex, replace)) => regex.replaceAllIn(acc, m => Regex.quoteReplacement(replace(m))) }
}
