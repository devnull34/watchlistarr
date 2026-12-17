package configuration

import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RawConfigFileSpec extends AnyFlatSpec with Matchers {

  private def tempConfig(content: Option[String]) = {
    val dir  = Files.createTempDirectory("watchlistarr-config")
    val file = dir.resolve("config.yaml").toFile
    content.foreach(c => Files.write(file.toPath, c.getBytes(StandardCharsets.UTF_8)))
    file
  }

  private val original = "sonarr:\n  apikey: \"abc\"\n"

  "FileAndSystemPropertyReader.writeRawConfigFile" should "write valid YAML and read it back" in {
    val file = tempConfig(Some(original))
    val yaml = "radarrInstances:\n  - name: main\n    apikey: \"x\"\nnotifications:\n  enabled: true\n"

    FileAndSystemPropertyReader.writeRawConfigFile(yaml, file).unsafeRunSync() shouldBe Right(())
    FileAndSystemPropertyReader.readRawConfigFile(file).unsafeRunSync() shouldBe yaml
    file.getParentFile.listFiles().map(_.getName).toList shouldBe List("config.yaml")
  }

  it should "create the file (and folder) when missing" in {
    val file = new java.io.File(tempConfig(None).getParentFile, "nested/config.yaml")
    FileAndSystemPropertyReader.readRawConfigFile(file).unsafeRunSync() shouldBe ""
    FileAndSystemPropertyReader.writeRawConfigFile("", file).unsafeRunSync() shouldBe Right(())
    file.exists() shouldBe true
  }

  it should "reject invalid YAML and leave the file untouched" in {
    val file = tempConfig(Some(original))
    val cases = List(
      "sonarr: [unclosed"                     -> "Invalid YAML",
      "- just\n- a list\n"                    -> "root must be a map",
      "sonarrInstances:\n  apikey: \"abc\"\n" -> "'sonarrInstances' must be a list of maps",
      "embyInstances:\n  - plain\n"           -> "'embyInstances' must be a list of maps"
    )
    cases.foreach { case (yaml, expected) =>
      FileAndSystemPropertyReader.writeRawConfigFile(yaml, file).unsafeRunSync() match {
        case Left(err) => err should include(expected)
        case Right(_)  => fail(s"accepted invalid YAML: $yaml")
      }
    }
    FileAndSystemPropertyReader.readRawConfigFile(file).unsafeRunSync() shouldBe original
  }
}
