ThisBuild / scalaVersion := "2.13.18"

lazy val root = (project in file("."))
  .settings(
    name                 := "watchlistarr",
    version              := "2.0.0",
    assembly / mainClass := Some("Server"),
    scalacOptions ++= Seq("-deprecation", "-feature", "-Wunused:imports"),
    Compile / resourceGenerators += Def.task {
      val file    = (Compile / resourceManaged).value / "version.properties"
      val content = s"version=${version.value}\n"
      IO.write(file, content)
      Seq(file)
    }.taskValue
  )

val angusMailVersion          = "2.0.5"
val caseInsensitiveVersion    = "1.5.0"
val catsCoreVersion           = "2.13.0"
val catsEffectVersion         = "3.7.1"
val circeGenericExtrasVersion = "0.14.4"
val circeVersion              = "0.14.17"
val http4sVersion             = "0.23.39"
val logbackVersion            = "1.5.38"
val scaffeineVersion          = "5.3.0"
val scalamockVersion          = "5.2.0"
val scalatestVersion          = "3.2.19"
val slf4jVersion              = "2.0.17"
val snakeYamlVersion          = "2.5"

libraryDependencies ++= Seq(
  "ch.qos.logback"      % "logback-classic"      % logbackVersion,
  "org.slf4j"           % "slf4j-api"            % slf4jVersion,
  "org.http4s"         %% "http4s-ember-client"  % http4sVersion,
  "org.http4s"         %% "http4s-ember-server"  % http4sVersion,
  "org.http4s"         %% "http4s-dsl"           % http4sVersion,
  "org.http4s"         %% "http4s-circe"         % http4sVersion,
  "org.http4s"         %% "http4s-client"        % http4sVersion,
  "org.http4s"         %% "http4s-core"          % http4sVersion,
  "io.circe"           %% "circe-core"           % circeVersion,
  "io.circe"           %% "circe-generic"        % circeVersion,
  "io.circe"           %% "circe-generic-extras" % circeGenericExtrasVersion,
  "org.typelevel"      %% "case-insensitive"     % caseInsensitiveVersion,
  "org.typelevel"      %% "cats-core"            % catsCoreVersion,
  "org.typelevel"      %% "cats-effect"          % catsEffectVersion,
  "org.yaml"            % "snakeyaml"            % snakeYamlVersion,
  "com.github.blemale" %% "scaffeine"            % scaffeineVersion,
  "io.circe"           %% "circe-parser"         % circeVersion,
  "org.eclipse.angus"   % "angus-mail"           % angusMailVersion,
  "org.scalamock"      %% "scalamock"            % scalamockVersion % Test,
  "org.scalatest"      %% "scalatest"            % scalatestVersion % Test
)

enablePlugins(JavaAppPackaging)

ThisBuild / assemblyMergeStrategy := {
  case "module-info.class"                    => MergeStrategy.discard
  case PathList("META-INF", "services", _*)   => MergeStrategy.filterDistinctLines
  case PathList("META-INF", f) if f.startsWith("javamail.") || f == "mailcap" || f == "mailcap.default" =>
    MergeStrategy.filterDistinctLines
  case PathList("META-INF", _*)               => MergeStrategy.discard
  case x =>
    val oldStrategy = (ThisBuild / assemblyMergeStrategy).value
    oldStrategy(x)
}
