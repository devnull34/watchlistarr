package sonarr

import io.circe.generic.auto._
import io.circe.syntax._
import io.circe.{Encoder, Json}

/** Payload for `POST /api/v3/series` (Sonarr v3 and v4+).
  *
  * `languageProfileId` is only required by Sonarr v3; Sonarr v4+ removed language profiles, so it is omitted from the
  * JSON when `None`. `seriesType` is `standard` or `anime` (see anime routing in [[SonarrUtils]]).
  */
private[sonarr] case class SonarrPost(
    title: String,
    tvdbId: Long,
    qualityProfileId: Int,
    rootFolderPath: String,
    addOptions: SonarrAddOptions,
    languageProfileId: Option[Int] = None,
    monitored: Boolean = true,
    seasonFolder: Boolean = true,
    tags: List[Int] = List.empty[Int],
    seriesType: String = "standard"
)

private[sonarr] object SonarrPost {
  implicit val encoder: Encoder[SonarrPost] = Encoder.instance { post =>
    Json
      .obj(
        "title"             -> post.title.asJson,
        "tvdbId"            -> post.tvdbId.asJson,
        "qualityProfileId"  -> post.qualityProfileId.asJson,
        "rootFolderPath"    -> post.rootFolderPath.asJson,
        "monitored"         -> post.monitored.asJson,
        "seasonFolder"      -> post.seasonFolder.asJson,
        "seriesType"        -> post.seriesType.asJson,
        "tags"              -> post.tags.asJson,
        "addOptions"        -> post.addOptions.asJson,
        "languageProfileId" -> post.languageProfileId.asJson
      )
      .dropNullValues
  }
}
