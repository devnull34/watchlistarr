package configuration

import io.circe.Codec
import io.circe.generic.extras.semiauto.deriveConfiguredCodec
import io.circe.generic.extras.{Configuration => CirceConfiguration}
import org.yaml.snakeyaml.{DumperOptions, Yaml}

import java.util
import scala.jdk.CollectionConverters._
import scala.util.Try

/** Editable, file-level view of `config.yaml` used by the Web UI settings forms.
  *
  * Unlike [[Configuration]] it holds the raw user input (profile/folder names, tag names) instead of the values resolved
  * against Sonarr/Radarr. Unset text fields are empty strings. Legacy single-instance blocks (`sonarr:`, `radarr:`,
  * `jellyfin:`, `emby:`) are presented as the first list entry and written back as `*Instances` lists.
  */
final case class ConfigDocument(
    intervalSeconds: Int = 120,
    plex: PlexDoc = PlexDoc(),
    sonarrInstances: List[ArrInstanceDoc] = Nil,
    radarrInstances: List[ArrInstanceDoc] = Nil,
    jellyfinInstances: List[MediaServerDoc] = Nil,
    embyInstances: List[MediaServerDoc] = Nil,
    notifications: NotificationsDoc = NotificationsDoc(),
    webui: WebUiDoc = WebUiDoc(),
    log: LogDoc = LogDoc()
)

final case class RoutingDoc(
    genres: List[String] = Nil,
    sources: List[String] = Nil,
    users: List[String] = Nil,
    default: Boolean = true
)

/** One Sonarr or Radarr instance. `seasonMonitoring`/`anime*` only apply to Sonarr, `availability`/`skipUnreleased`
  * only to Radarr.
  */
final case class ArrInstanceDoc(
    name: String = "",
    baseUrl: String = "",
    apikey: String = "",
    qualityProfile: String = "",
    rootFolder: String = "",
    bypassIgnored: Boolean = false,
    tags: List[String] = Nil,
    seasonMonitoring: String = "",
    animeRootFolder: String = "",
    animeQualityProfile: String = "",
    availability: String = "",
    skipUnreleased: Boolean = false,
    routing: RoutingDoc = RoutingDoc()
)

final case class MediaServerDoc(
    name: String = "",
    baseUrl: String = "",
    apikey: String = "",
    users: List[String] = Nil,
    enabled: Boolean = true
)

final case class PlexDoc(
    tokens: List[String] = Nil,
    skipFriendSync: Boolean = false,
    friendsInclude: List[String] = Nil,
    friendsExclude: List[String] = Nil,
    perUserTags: Boolean = false,
    fullSyncInterval: String = ""
)

final case class NotificationsDoc(
    enabled: Boolean = false,
    discordWebhookUrl: String = "",
    slackWebhookUrl: String = "",
    webhookUrl: String = "",
    ntfyUrl: String = "",
    ntfyTopic: String = "",
    gotifyUrl: String = "",
    gotifyToken: String = "",
    onMovieAdded: Boolean = true,
    onSeriesAdded: Boolean = true,
    onError: Boolean = true,
    onTokenExpired: Boolean = true,
    ntfyToken: String = "",
    ntfyUsername: String = "",
    ntfyPassword: String = "",
    telegram: TelegramDoc = TelegramDoc(),
    pushover: PushoverDoc = PushoverDoc(),
    pushbullet: PushbulletDoc = PushbulletDoc(),
    email: EmailDoc = EmailDoc()
)

final case class TelegramDoc(botToken: String = "", chatId: String = "", disableNotification: Boolean = false)

/** `priority` is kept as text so "unset" (Pushover's default) stays distinguishable from 0. */
final case class PushoverDoc(appToken: String = "", userKey: String = "", priority: String = "", sound: String = "", device: String = "")

final case class PushbulletDoc(accessToken: String = "", channelTag: String = "", deviceIden: String = "")

/** `port` 0 means the default for the chosen security (465 for TLS, else 587). */
final case class EmailDoc(
    host: String = "",
    port: Int = 0,
    tls: Boolean = false,
    starttls: Boolean = true,
    username: String = "",
    password: String = "",
    from: String = "",
    to: List[String] = Nil
)

final case class WebUiDoc(
    enabled: Boolean = false,
    httpEnabled: Boolean = true,
    httpPort: Int = 9090,
    httpsEnabled: Boolean = false,
    httpsPort: Int = 9443,
    tlsKeystorePath: String = "",
    tlsKeystorePassword: String = "",
    tlsHostnames: List[String] = Nil
)

final case class LogDoc(level: String = "", format: String = "")

object ConfigDocument {

  private implicit val circeConfig: CirceConfiguration = CirceConfiguration.default.withDefaults

  implicit val routingCodec: Codec[RoutingDoc]             = deriveConfiguredCodec
  implicit val arrCodec: Codec[ArrInstanceDoc]             = deriveConfiguredCodec
  implicit val mediaCodec: Codec[MediaServerDoc]           = deriveConfiguredCodec
  implicit val plexCodec: Codec[PlexDoc]                   = deriveConfiguredCodec
  implicit val telegramCodec: Codec[TelegramDoc]           = deriveConfiguredCodec
  implicit val pushoverCodec: Codec[PushoverDoc]           = deriveConfiguredCodec
  implicit val pushbulletCodec: Codec[PushbulletDoc]       = deriveConfiguredCodec
  implicit val emailCodec: Codec[EmailDoc]                 = deriveConfiguredCodec
  implicit val notificationsCodec: Codec[NotificationsDoc] = deriveConfiguredCodec
  implicit val webUiCodec: Codec[WebUiDoc]                 = deriveConfiguredCodec
  implicit val logCodec: Codec[LogDoc]                     = deriveConfiguredCodec
  implicit val codec: Codec[ConfigDocument]                = deriveConfiguredCodec

  /** Parses YAML text (as validated by [[FileAndSystemPropertyReader.validateYaml]]) into a document. */
  def fromYaml(yaml: String, fallback: String => Option[String] = _ => None): Either[String, ConfigDocument] =
    FileAndSystemPropertyReader.validateYaml(yaml).map(fromFlat(_, fallback))

  /** Builds the document from flattened `config.yaml` keys (see `FileAndSystemPropertyReader.flattenYaml`).
    *
    * @param fallback
    *   values used when a key is not in the file (system properties / environment), mirroring the reader precedence.
    *   Instances only come from the file.
    */
  def fromFlat(flat: Map[String, String], fallback: String => Option[String] = _ => None): ConfigDocument = {
    def opt(key: String): Option[String] =
      flat.get(key).orElse(fallback(key)).map(_.trim).filter(_.nonEmpty)
    def str(key: String): String                    = opt(key).getOrElse("")
    def list(key: String): List[String]             = opt(key).toList.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)
    def bool(key: String, default: Boolean): Boolean = opt(key).flatMap(_.toBooleanOption).getOrElse(default)
    def int(key: String, default: Int): Int         = opt(key).flatMap(_.toIntOption).getOrElse(default)

    /** Prefixes of the legacy block (if any key exists) and every list entry, with their default names. */
    def prefixes(legacy: String, listKey: String, legacyName: String): List[(String, String)] = {
      val legacyEntry = if (flat.keys.exists(_.startsWith(s"$legacy."))) List(legacy -> legacyName) else Nil
      val listed = (0 until Keys.MaxInstances).toList.collect {
        case i if flat.keys.exists(_.startsWith(s"$listKey.$i.")) => s"$listKey.$i" -> s"$legacy-${i + 1}"
      }
      legacyEntry ++ listed
    }

    def arr(legacy: String, listKey: String): List[ArrInstanceDoc] =
      prefixes(legacy, listKey, "default").map { case (p, defaultName) =>
        import Keys.Instance._
        ArrInstanceDoc(
          name = opt(s"$p.$name").getOrElse(defaultName),
          baseUrl = str(s"$p.$baseUrl"),
          apikey = str(s"$p.$apiKey"),
          qualityProfile = str(s"$p.$qualityProfile"),
          rootFolder = str(s"$p.$rootFolder"),
          bypassIgnored = bool(s"$p.$bypassIgnored", default = false),
          tags = list(s"$p.$tags"),
          seasonMonitoring = str(s"$p.$seasonMonitoring"),
          animeRootFolder = str(s"$p.$animeRootFolder"),
          animeQualityProfile = str(s"$p.$animeQualityProfile"),
          availability = str(s"$p.$availability"),
          skipUnreleased = bool(s"$p.$skipUnreleased", default = false),
          routing = RoutingDoc(
            genres = list(s"$p.$routingGenres"),
            sources = list(s"$p.$routingSources"),
            users = list(s"$p.$routingUsers"),
            default = bool(s"$p.$routingDefault", default = true)
          )
        )
      }

    def media(legacy: String, listKey: String): List[MediaServerDoc] =
      prefixes(legacy, listKey, legacy).map { case (p, defaultName) =>
        import Keys.Instance._
        MediaServerDoc(
          name = opt(s"$p.$name").getOrElse(defaultName),
          baseUrl = str(s"$p.$baseUrl"),
          apikey = str(s"$p.$apiKey"),
          users = list(s"$p.$users"),
          enabled = bool(s"$p.$enabled", default = true)
        )
      }

    val defaults = WebUiDoc()
    ConfigDocument(
      intervalSeconds = int(Keys.intervalSeconds, 120),
      plex = PlexDoc(
        tokens = list(Keys.plexToken),
        skipFriendSync = bool(Keys.skipFriendSync, default = false),
        friendsInclude = list(Keys.friendsInclude),
        friendsExclude = list(Keys.friendsExclude),
        perUserTags = bool(Keys.perUserTags, default = false),
        fullSyncInterval = str(Keys.fullSyncInterval)
      ),
      sonarrInstances = arr(Keys.sonarrPrefix, Keys.sonarrInstancesPrefix),
      radarrInstances = arr(Keys.radarrPrefix, Keys.radarrInstancesPrefix),
      jellyfinInstances = media(Keys.jellyfinPrefix, Keys.jellyfinInstances),
      embyInstances = media(Keys.embyPrefix, Keys.embyInstances),
      notifications = NotificationsDoc(
        enabled = bool(Keys.notificationsEnabled, default = false),
        discordWebhookUrl = str(Keys.notificationsDiscord),
        slackWebhookUrl = str(Keys.notificationsSlack),
        webhookUrl = str(Keys.notificationsWebhook),
        ntfyUrl = str(Keys.notificationsNtfyUrl),
        ntfyTopic = str(Keys.notificationsNtfyTopic),
        gotifyUrl = str(Keys.notificationsGotifyUrl),
        gotifyToken = str(Keys.notificationsGotifyToken),
        onMovieAdded = bool(Keys.notificationsOnMovieAdded, default = true),
        onSeriesAdded = bool(Keys.notificationsOnSeriesAdded, default = true),
        onError = bool(Keys.notificationsOnError, default = true),
        onTokenExpired = bool(Keys.notificationsOnTokenExpired, default = true),
        ntfyToken = str(Keys.notificationsNtfyToken),
        ntfyUsername = str(Keys.notificationsNtfyUsername),
        ntfyPassword = str(Keys.notificationsNtfyPassword),
        telegram = TelegramDoc(
          botToken = str(Keys.telegramBotToken),
          chatId = str(Keys.telegramChatId),
          disableNotification = bool(Keys.telegramDisableNotification, default = false)
        ),
        pushover = PushoverDoc(
          appToken = str(Keys.pushoverAppToken),
          userKey = str(Keys.pushoverUserKey),
          priority = str(Keys.pushoverPriority),
          sound = str(Keys.pushoverSound),
          device = str(Keys.pushoverDevice)
        ),
        pushbullet = PushbulletDoc(
          accessToken = str(Keys.pushbulletAccessToken),
          channelTag = str(Keys.pushbulletChannelTag),
          deviceIden = str(Keys.pushbulletDeviceIden)
        ),
        email = {
          val tls = bool(Keys.emailTls, default = false)
          EmailDoc(
            host = str(Keys.emailHost),
            port = int(Keys.emailPort, 0),
            tls = tls,
            starttls = bool(Keys.emailStarttls, default = !tls),
            username = str(Keys.emailUsername),
            password = str(Keys.emailPassword),
            from = str(Keys.emailFrom),
            to = list(Keys.emailTo)
          )
        }
      ),
      webui = WebUiDoc(
        enabled = bool(Keys.webuiEnabled, defaults.enabled),
        httpEnabled = bool(Keys.webuiHttpEnabled, defaults.httpEnabled),
        httpPort = int(Keys.webuiHttpPort, int(Keys.metricsPort, defaults.httpPort)),
        httpsEnabled = bool(Keys.webuiHttpsEnabled, defaults.httpsEnabled),
        httpsPort = int(Keys.webuiHttpsPort, defaults.httpsPort),
        tlsKeystorePath = str(Keys.webuiTlsKeystorePath),
        tlsKeystorePassword = str(Keys.webuiTlsKeystorePassword),
        tlsHostnames = list(Keys.webuiTlsHostnames)
      ),
      log = LogDoc(level = str(Keys.logLevel), format = str(Keys.logFormat))
    )
  }

  /** Renders `doc` as YAML, merged into `existingYaml` so keys the document does not manage (e.g. `plex.watchlist1`,
    * `metrics`) are kept. Legacy single-instance blocks are replaced by the `*Instances` lists. Comments are not kept.
    */
  def toYaml(doc: ConfigDocument, existingYaml: String = ""): Either[String, String] =
    validate(doc).flatMap { _ =>
      Try(Option(new Yaml().load[Object](existingYaml))).toEither.left
        .map(e => s"Invalid existing YAML: ${FileAndSystemPropertyReader.yamlError(e)}")
        .map {
          case Some(m: util.Map[_, _]) =>
            val copy = new util.LinkedHashMap[String, Object]()
            m.asScala.foreach { case (k, v) => copy.put(k.toString, v.asInstanceOf[Object]) }
            copy
          case _ => new util.LinkedHashMap[String, Object]()
        }
        .map { root =>
          List(Keys.sonarrPrefix, Keys.radarrPrefix, Keys.jellyfinPrefix, Keys.embyPrefix).foreach(root.remove)

          section(root, "interval").put("seconds", Int.box(doc.intervalSeconds))

          val plex = section(root, "plex")
          putList(plex, "token", doc.plex.tokens)
          plex.put("skipfriendsync", Boolean.box(doc.plex.skipFriendSync))
          val friends = section(plex, "friends")
          putList(friends, "include", doc.plex.friendsInclude)
          putList(friends, "exclude", doc.plex.friendsExclude)
          if (friends.isEmpty) plex.remove("friends")
          plex.put("perUserTags", Boolean.box(doc.plex.perUserTags))
          putStr(plex, "fullSyncInterval", doc.plex.fullSyncInterval)

          putInstances(root, Keys.sonarrInstancesPrefix, doc.sonarrInstances.map(arrMap(_, sonarr = true)))
          putInstances(root, Keys.radarrInstancesPrefix, doc.radarrInstances.map(arrMap(_, sonarr = false)))
          putInstances(root, Keys.jellyfinInstances, doc.jellyfinInstances.map(mediaMap))
          putInstances(root, Keys.embyInstances, doc.embyInstances.map(mediaMap))

          val n = section(root, "notifications")
          n.put("enabled", Boolean.box(doc.notifications.enabled))
          putStr(n, "discordWebhookUrl", doc.notifications.discordWebhookUrl)
          putStr(n, "slackWebhookUrl", doc.notifications.slackWebhookUrl)
          putStr(n, "webhookUrl", doc.notifications.webhookUrl)
          putStr(n, "ntfyUrl", doc.notifications.ntfyUrl)
          putStr(n, "ntfyTopic", doc.notifications.ntfyTopic)
          putStr(n, "gotifyUrl", doc.notifications.gotifyUrl)
          putStr(n, "gotifyToken", doc.notifications.gotifyToken)
          n.put("onMovieAdded", Boolean.box(doc.notifications.onMovieAdded))
          n.put("onSeriesAdded", Boolean.box(doc.notifications.onSeriesAdded))
          n.put("onError", Boolean.box(doc.notifications.onError))
          n.put("onTokenExpired", Boolean.box(doc.notifications.onTokenExpired))
          putStr(n, "ntfyToken", doc.notifications.ntfyToken)
          putStr(n, "ntfyUsername", doc.notifications.ntfyUsername)
          putStr(n, "ntfyPassword", doc.notifications.ntfyPassword)

          val tg = section(n, "telegram")
          putStr(tg, "botToken", doc.notifications.telegram.botToken)
          putStr(tg, "chatId", doc.notifications.telegram.chatId)
          putFlag(tg, "disableNotification", doc.notifications.telegram.disableNotification)
          if (tg.isEmpty) n.remove("telegram")

          val po = section(n, "pushover")
          putStr(po, "appToken", doc.notifications.pushover.appToken)
          putStr(po, "userKey", doc.notifications.pushover.userKey)
          doc.notifications.pushover.priority.trim.toIntOption match {
            case Some(p) => po.put("priority", Int.box(p))
            case None    => po.remove("priority")
          }
          putStr(po, "sound", doc.notifications.pushover.sound)
          putStr(po, "device", doc.notifications.pushover.device)
          if (po.isEmpty) n.remove("pushover")

          val pb = section(n, "pushbullet")
          putStr(pb, "accessToken", doc.notifications.pushbullet.accessToken)
          putStr(pb, "channelTag", doc.notifications.pushbullet.channelTag)
          putStr(pb, "deviceIden", doc.notifications.pushbullet.deviceIden)
          if (pb.isEmpty) n.remove("pushbullet")

          val e     = doc.notifications.email
          val email = section(n, "email")
          putStr(email, "host", e.host)
          if (e.port > 0) email.put("port", Int.box(e.port)) else email.remove("port")
          putStr(email, "username", e.username)
          putStr(email, "password", e.password)
          putStr(email, "from", e.from)
          putList(email, "to", e.to)
          if (email.isEmpty) n.remove("email")
          else {
            email.put("tls", Boolean.box(e.tls))
            email.put("starttls", Boolean.box(e.starttls))
          }

          val w = section(root, "webui")
          w.put("enabled", Boolean.box(doc.webui.enabled))
          w.put("httpEnabled", Boolean.box(doc.webui.httpEnabled))
          w.put("httpPort", Int.box(doc.webui.httpPort))
          w.put("httpsEnabled", Boolean.box(doc.webui.httpsEnabled))
          w.put("httpsPort", Int.box(doc.webui.httpsPort))
          putStr(w, "tlsKeystorePath", doc.webui.tlsKeystorePath)
          putStr(w, "tlsKeystorePassword", doc.webui.tlsKeystorePassword)
          putList(w, "tlsHostnames", doc.webui.tlsHostnames)

          val l = section(root, "log")
          putStr(l, "level", doc.log.level)
          putStr(l, "format", doc.log.format)
          if (l.isEmpty) root.remove("log")

          dump(root)
        }
    }

  /** Field-level checks the YAML structure can't express. */
  def validate(doc: ConfigDocument): Either[String, Unit] = {
    def port(label: String, p: Int) = if (p > 0 && p < 65536) None else Some(s"$label must be between 1 and 65535")
    def names(kind: String, all: List[String]) =
      all.groupBy(_.trim.toLowerCase).collectFirst { case (n, xs) if n.nonEmpty && xs.size > 1 => s"Duplicate $kind instance name '$n'" }
    def missingKey(kind: String, all: List[(String, String)]) =
      all.collectFirst { case (n, key) if key.trim.isEmpty => s"$kind instance '${if (n.isEmpty) "(unnamed)" else n}' needs an API key" }

    List(
      if (doc.intervalSeconds < 10) Some("Sync interval must be at least 10 seconds") else None,
      port("HTTP port", doc.webui.httpPort),
      port("HTTPS port", doc.webui.httpsPort),
      if (doc.webui.enabled && !doc.webui.httpEnabled && !doc.webui.httpsEnabled)
        Some("Enable HTTP or HTTPS, otherwise the Web UI is unreachable")
      else None,
      names("Sonarr", doc.sonarrInstances.map(_.name)),
      names("Radarr", doc.radarrInstances.map(_.name)),
      names("Jellyfin", doc.jellyfinInstances.map(_.name)),
      names("Emby", doc.embyInstances.map(_.name)),
      missingKey("Sonarr", doc.sonarrInstances.map(i => i.name -> i.apikey)),
      missingKey("Radarr", doc.radarrInstances.map(i => i.name -> i.apikey)),
      missingKey("Jellyfin", doc.jellyfinInstances.map(i => i.name -> i.apikey)),
      missingKey("Emby", doc.embyInstances.map(i => i.name -> i.apikey)),
      Option(doc.notifications.pushover.priority.trim).filter(_.nonEmpty).flatMap { p =>
        if (p.toIntOption.exists(v => v >= -2 && v <= 2)) None else Some("Pushover priority must be between -2 and 2")
      },
      if (doc.notifications.email.port < 0 || doc.notifications.email.port > 65535) Some("SMTP port must be between 1 and 65535")
      else None,
      if (doc.notifications.email.tls && doc.notifications.email.starttls) Some("Choose either SMTP TLS or STARTTLS, not both")
      else None,
      if ((doc.sonarrInstances ++ doc.radarrInstances).size + (doc.jellyfinInstances ++ doc.embyInstances).size > Keys.MaxInstances * 4)
        Some("Too many instances")
      else None
    ).flatten.headOption.toLeft(())
  }

  private def arrMap(i: ArrInstanceDoc, sonarr: Boolean): util.Map[String, Object] = {
    val m = new util.LinkedHashMap[String, Object]()
    putStr(m, "name", i.name)
    putStr(m, "baseUrl", i.baseUrl)
    putStr(m, "apikey", i.apikey)
    putStr(m, "qualityProfile", i.qualityProfile)
    putStr(m, "rootFolder", i.rootFolder)
    m.put("bypassIgnored", Boolean.box(i.bypassIgnored))
    putList(m, "tags", i.tags)
    if (sonarr) {
      putStr(m, "seasonMonitoring", i.seasonMonitoring)
      putStr(m, "animeRootFolder", i.animeRootFolder)
      putStr(m, "animeQualityProfile", i.animeQualityProfile)
    } else {
      putStr(m, "availability", i.availability)
      m.put("skipUnreleased", Boolean.box(i.skipUnreleased))
    }
    val r = new util.LinkedHashMap[String, Object]()
    putList(r, "genres", i.routing.genres)
    putList(r, "sources", i.routing.sources)
    putList(r, "users", i.routing.users)
    if (!r.isEmpty || !i.routing.default) r.put("default", Boolean.box(i.routing.default))
    if (!r.isEmpty) m.put("routing", r)
    m
  }

  private def mediaMap(i: MediaServerDoc): util.Map[String, Object] = {
    val m = new util.LinkedHashMap[String, Object]()
    putStr(m, "name", i.name)
    putStr(m, "baseUrl", i.baseUrl)
    putStr(m, "apikey", i.apikey)
    putList(m, "users", i.users)
    m.put("enabled", Boolean.box(i.enabled))
    m
  }

  /** The nested map under `key`, replacing any non-map value. */
  private def section(parent: util.Map[String, Object], key: String): util.Map[String, Object] =
    parent.get(key) match {
      case m: util.Map[_, _] =>
        val copy = new util.LinkedHashMap[String, Object]()
        m.asScala.foreach { case (k, v) => copy.put(k.toString, v.asInstanceOf[Object]) }
        parent.put(key, copy)
        copy
      case _ =>
        val created = new util.LinkedHashMap[String, Object]()
        parent.put(key, created)
        created
    }

  private def putStr(m: util.Map[String, Object], key: String, value: String): Unit =
    if (value.trim.isEmpty) m.remove(key) else { m.put(key, value.trim); () }

  /** Writes `true`, removes the key for `false` (the default), so unused sections stay empty. */
  private def putFlag(m: util.Map[String, Object], key: String, value: Boolean): Unit =
    if (value) { m.put(key, Boolean.box(true)); () } else { m.remove(key); () }

  private def putList(m: util.Map[String, Object], key: String, values: List[String]): Unit = {
    val clean = values.map(_.trim).filter(_.nonEmpty)
    if (clean.isEmpty) m.remove(key) else { m.put(key, new util.ArrayList[Object](clean.asJava)); () }
  }

  private def putInstances(root: util.Map[String, Object], key: String, entries: List[util.Map[String, Object]]): Unit =
    if (entries.isEmpty) root.remove(key) else { root.put(key, new util.ArrayList[Object](entries.asJava)); () }

  private def dump(root: util.Map[String, Object]): String = {
    val options = new DumperOptions()
    options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK)
    options.setIndent(2)
    options.setIndicatorIndent(2)
    options.setIndentWithIndicator(true)
    options.setPrettyFlow(true)
    options.setSplitLines(false)
    "# Managed by the watchlistarr Web UI. Manual edits are kept, comments are not.\n" + new Yaml(options).dump(root)
  }
}
