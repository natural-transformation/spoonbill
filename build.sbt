val scala3Version = "3.3.9"

val avocetVersion = "2.0.2"

val akkaVersion     = "2.6.19"
val akkaHttpVersion = "10.2.9"

val pekkoVersion     = "2.0.0"
val pekkoHttpVersion = "2.0.1"

val circeVersion = "0.14.1"
val ce2Version   = "2.5.5"
val ce3Version   = "3.3.12"

val zioVersion     = "1.0.18"
val zio2Version    = "2.1.27"
val zioHttpVersion = ZioHttpRuntime.upstreamVersion

val fs2ce2Version = "2.5.11"
val fs2ce3Version = "3.2.8"
val monixVersion  = "3.4.1"
val scodecVersion = "1.1.34"

scalaVersion := scala3Version

def releaseVersion: String = sys.env.getOrElse("RELEASE_VERSION", "")
def isRelease: Boolean     = releaseVersion != ""
val BaseVersion            = "16.0.0"
def publishVersion: String = if (isRelease) releaseVersion else s"$BaseVersion-SNAPSHOT"

ThisBuild / version := publishVersion

val unusedRepo = Some(Resolver.file("Unused transient repository", file("target/unusedrepo")))

// Suppress false-positive lint warnings for keys used by sbt-header and sbt's run task
Global / excludeLintKeys ++= Set(headerLicense, mainClass)


// OSSRH (Nexus 2) is sunset; publishing happens via Sonatype Central.
//
// - SNAPSHOTs: publish directly to the Central Portal snapshots repository.
// - Releases: `publishSigned` stages the signed bundle locally (sbt's `localStaging`), then
//   sbt's built-in `sonaRelease` uploads it to the Central Portal and releases it.
//
// Docs:
// - https://central.sonatype.org/pages/ossrh-eol/
// - https://central.sonatype.org/publish/publish-portal-snapshots/
// - https://www.scala-sbt.org/1.x/docs/Using-Sonatype.html
val CentralPortalHost          = "central.sonatype.com"
val CentralPortalSnapshotsRepo = "https://central.sonatype.com/repository/maven-snapshots/"
val CentralNexusRealm          = "Sonatype Nexus Repository Manager"

// Dependency resolution:
// If we depend on SNAPSHOT artifacts (eg avocet during local development), we must add the
// Central Portal snapshots repository as a resolver. Maven Central does NOT host snapshots.
ThisBuild / resolvers ++=
  (if (avocetVersion.endsWith("-SNAPSHOT")) Seq("central-portal-snapshots" at CentralPortalSnapshotsRepo)
   else Nil)

// Publishing credentials (env vars):
// - SONATYPE_CENTRAL_*: the Central Portal user token, used for snapshots and for `sonaRelease`
val CentralUserEnvVar = "SONATYPE_CENTRAL_USERNAME"
val CentralPassEnvVar = "SONATYPE_CENTRAL_PASSWORD"

def envUserPass(userKey: String, passKey: String): Option[(String, String)] = {
  val user = sys.env.getOrElse(userKey, "")
  val pass = sys.env.getOrElse(passKey, "")
  if (user.nonEmpty && pass.nonEmpty) Some((user, pass)) else None
}

// Publishing credentials:
//
// We support either:
// - ~/.sbt/sonatype_credentials (local)
// - SONATYPE_CENTRAL_USERNAME / SONATYPE_CENTRAL_PASSWORD (CI)
//
// Both the snapshots repository and sbt's Central client look the credential up by the host
// `central.sonatype.com`, so one credential serves both.
def sonatypeCredentials: Seq[Credentials] = {
  val credsFile = Path.userHome / ".sbt" / "sonatype_credentials"
  val userPassFromFile: Option[(String, String)] =
    if (credsFile.exists()) {
      val kv =
        IO.readLines(credsFile)
          .iterator
          .map(_.trim)
          .filter(l => l.nonEmpty && !l.startsWith("#"))
          .flatMap { l =>
            l.split("=", 2) match {
              case Array(k, v) => Some((k.trim.toLowerCase, v.trim))
              case _           => None
            }
          }
          .toMap

      val user = kv.get("user").orElse(kv.get("username")).getOrElse("")
      val pass = kv.getOrElse("password", "")

      if (user.nonEmpty && pass.nonEmpty) Some((user, pass)) else None
    } else None

  envUserPass(CentralUserEnvVar, CentralPassEnvVar).orElse(userPassFromFile).toSeq.map { case (user, pass) =>
    Credentials(CentralNexusRealm, CentralPortalHost, user, pass)
  }
}

// IMPORTANT:
// The release CI runs `sbt sonaRelease` from the root aggregator project.
// Root does NOT use `publishSettings`, so the credentials are wired at the build level.
ThisBuild / credentials ++= sonatypeCredentials

val dontPublishSettings = Seq(
  publish         := {},
  publishTo       := unusedRepo,
  publishArtifact := false,
  headerLicense   := None
)

val publishSettings = Seq(
  publishMavenStyle      := true,
  Test / publishArtifact := false,
  pomIncludeRepository   := { _ => false },
  // For snapshots, publish directly to the Central Portal snapshots repository.
  // For releases, stage the bundle locally; `sonaRelease` uploads and releases it.
  publishTo := {
    if (version.value.endsWith("-SNAPSHOT")) Some("central-portal-snapshots" at CentralPortalSnapshotsRepo)
    else localStaging.value
  },
  homepage      := Some(uri("https://github.com/natural-transformation/spoonbill")),
  scmInfo       := Some(ScmInfo(uri("https://github.com/natural-transformation/spoonbill"), "git@github.com:natural-transformation/spoonbill.git")),
  developers    := List(Developer("natural-transformation", "natural-transformation", "zli@natural-transformation.com", uri("https://github.com/natural-transformation"))),
  headerLicense := Some(HeaderLicense.ALv2("2024", "Natural Transformation BV")),
  licenses      := Seq("Apache-2.0" -> uri("http://www.apache.org/licenses/LICENSE-2.0.txt"))
)

val commonSettings = publishSettings ++ Seq(
  organization := "com.natural-transformation",
  scalaVersion       := scala3Version,
  version            := publishVersion,
  scalafmtOnCompile  := false,
  libraryDependencies ++= Seq(
    "org.scalatest"     %% "scalatest"       % "3.2.9"   % Test,
    "org.scalatestplus" %% "scalacheck-1-15" % "3.2.9.0" % Test
  ),
  //javaOptions in Test += "-XX:-OmitStackTraceInFastThrow",
  scalacOptions ++= Seq(
    "-deprecation",
    "-feature",
    "-language:postfixOps",
    "-language:implicitConversions",
    "-language:higherKinds",
    "-Ykind-projector"
  )
)

val exampleSettings = commonSettings ++ dontPublishSettings ++ Seq(
  libraryDependencies += "org.slf4j" % "slf4j-simple" % "2.0.9"
)

val modules  = file("modules")
val interop  = file("interop")
val examples = file("examples")
val misc     = file("misc")

@transient lazy val generateBrowserProtocol = taskKey[File]("Regenerate browser protocol constants from Scala")

// The entries of every published JAR of the root aggregate, as JSON: one
// object per module with its artifact name and the paths in its main JAR. The
// entries come from the JAR's mappings, so they include what packaging adds to
// the compiled classes (the ZIO HTTP runtime adds upstream classes).
// scripts/check-split-packages.mjs reads the file and refuses a package that
// two modules an application can install together both contain.
// Transient: the task writes the file each time; sbt 2 does not cache it.
@transient lazy val publishedJarEntries =
  taskKey[File]("List the entries of the main JAR of every published module")

// sbt 1's `export <project>/<Config>/fullClasspath` printed the absolute classpath on one
// line, and benchmark and browser scripts read that line from the log. sbt 2 prints
// virtual references (`${OUT}/...`) instead, so this task prints the absolute paths the
// same way: `sbt <project>/<Config>/printClasspath`. Like sbt 1's export stream, it also
// writes the line to `<target>/<config>-classpath.txt` (for example
// target/out/jvm/scala-3.3.9/spoonbill-zio-http/runtime-classpath.txt).
// scripts/classpath-command.sh picks the right command for a checkout on either sbt version.
@transient lazy val printClasspath =
  taskKey[Unit]("Print the absolute fullClasspath on one line, like sbt 1's export")

def printClasspathIn(config: Configuration): Setting[?] =
  config / printClasspath := Def.uncached {
    val converter = fileConverter.value
    val paths     = (config / fullClasspath).value.map(entry => converter.toPath(entry.data).toAbsolutePath.toString)
    val line      = paths.mkString(java.io.File.pathSeparator)
    IO.write(target.value / s"${config.id.toLowerCase}-classpath.txt", line + "\n")
    println(line)
  }

// Bare settings apply to every subproject in sbt 2.
printClasspathIn(Compile)
printClasspathIn(Runtime)
printClasspathIn(Test)

lazy val core = project
  .in(modules / "core")
  .settings(commonSettings*)
  .settings(normalizedName := "spoonbill-core")

lazy val bytes = project
  .in(modules / "bytes")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-bytes"
  )

lazy val effect = project
  .in(modules / "effect")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-effect"
  )
  .dependsOn(bytes)

lazy val web = project
  .in(modules / "web")

  .settings(commonSettings*)
  .settings(
    description    := "Collection of data classes for Web Standards support",
    normalizedName := "spoonbill-web"
  )

lazy val http = project
  .in(modules / "http")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-http",
    libraryDependencies ++= Seq(
      ("com.typesafe.akka" %% "akka-actor-typed" % akkaVersion     % Test).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-stream"      % akkaVersion     % Test).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-http"        % akkaHttpVersion % Test).cross(CrossVersion.for3Use2_13)
    )
  )
  .dependsOn(effect, web)

lazy val webDsl = project
  .in(modules / "web-dsl")

  .settings(commonSettings*)
  .settings(
    description    := "Convenient DSL for web purposes",
    normalizedName := "spoonbill-web-dsl"
  )
  .dependsOn(effect, web)

lazy val spoonbill = project
  .in(modules / "spoonbill")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "extension-runtime-tests",
    // Compile the published laws with the model and in-memory tests
    // without creating a project cycle through storageTestkit.
    Test / unmanagedSources += (LocalRootProject / baseDirectory).value /
      "modules/storage-testkit/src/main/scala/spoonbill/state/testkit/StorageConformance.scala",
    libraryDependencies ++= Seq(
      "com.natural-transformation" %% "avocet-core"   % avocetVersion,
      "com.natural-transformation" %% "avocet-events" % avocetVersion
    ),
    Compile / resourceGenerators += Def.task {
      val source = baseDirectory.value / "src" / "main" / "es6"
      val frontend = baseDirectory.value / "src" / "main" / "scala" / "spoonbill" / "internal" / "Frontend.scala"
      val target = (Compile / resourceManaged).value / "static"
      val log    = streams.value.log
      val root   = (LocalRootProject / baseDirectory).value
      val inputs = (source ** "*.js").get().toSet ++ Set(frontend, root / "project" / "JsUtils.scala",
        root / "project" / "plugins.sbt", root / "build.sbt")
      // Repeated compile/test/publish tasks share the verified emitted client.
      // Hash inputs and outputs so protocol or build changes still regenerate it.
      FileFunction.cached(streams.value.cacheDirectory / "browser-client", FilesInfo.hash, FilesInfo.hash) { _ =>
        JsUtils.assembleJs(source, frontend, target, log).toSet
      }(inputs).toSeq.sortBy(_.getName)
    }.taskValue,
    generateBrowserProtocol := JsUtils.writeClientProtocol(
      baseDirectory.value / "src" / "main" / "scala" / "spoonbill" / "internal" / "Frontend.scala",
      baseDirectory.value / "src" / "main" / "es6" / "protocol.js"
    )
  )
  .dependsOn(core, effect, web)

lazy val securityJdbc = project
  .in(modules / "security-jdbc")
  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-security-jdbc",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "performance-support" / "scala",
    // These integration suites bootstrap shared tables in one disposable database.
    Test / parallelExecution := false,
    libraryDependencies += "org.postgresql" % "postgresql" % "42.7.13" % Test
  )
  // Exercise cancellation on the real JDBC client with test-only effect adapters.
  .dependsOn(spoonbill, authTestkit % "test->compile", recoveryTestkit % "test->compile",
    storageTestkit % "test->compile", ce3 % "test->compile", zio2 % "test->compile")

// Conformance kit for browser persistence providers: the provider-independent
// laws and their fixture contract live in main sources, in a package of their
// own, so a provider project runs them in test scope. The kit's own tests run
// them against the in-memory provider, which lives in the module it depends on.
lazy val authTestkit = project
  .in(modules / "auth-testkit")
  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-auth-testkit",
    description    := "Conformance laws and the fixture contract for browser persistence providers",
    libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.9"
  )
  .dependsOn(spoonbill)

// Published conformance kit for portable UI recovery adapters: payload laws,
// the fixture contract and the in-memory reference host live in main sources
// so an independent adapter project consumes them in test scope.
lazy val recoveryTestkit = project
  .in(modules / "recovery-testkit")
  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-recovery-testkit",
    description    := "Conformance laws and reference fixtures for portable UI recovery adapters",
    libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.9"
  )
  .dependsOn(spoonbill)

// Repository adapters run these laws against their own controlled stores.
lazy val storageTestkit = project
  .in(modules / "storage-testkit")
  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-storage-testkit",
    description    := "Conformance laws and the fixture contract for page storage repositories",
    // The suite is public. Promote the common ScalaTest dependency so
    // consumers get it once, with compile scope in the published POM.
    libraryDependencies ~= (_.map {
      case dep if dep.organization == "org.scalatest" && dep.name == "scalatest" => dep.withConfigurations(None)
      case dep => dep
    })
  )
  .dependsOn(spoonbill)

lazy val standalone = project
  .in(modules / "standalone")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-standalone"
  )
  .dependsOn(spoonbill, http, ce3 % "test->compile")

lazy val testkit = project
  .in(modules / "testkit")

  .settings(commonSettings*)
  .settings(
    normalizedName                         := "spoonbill-testkit",
    libraryDependencies += "org.graalvm.js" % "js" % "20.3.0"
  )
  .dependsOn(spoonbill)

// Interop

lazy val akka = project
  .in(interop / "akka")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-akka",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "reactive-streams-tests",
    Test / unmanagedResourceDirectories += (LocalRootProject / baseDirectory).value / "modules" / "http" / "src" / "test" / "resources",
    libraryDependencies ++= Seq(
      ("com.typesafe.akka" %% "akka-actor"  % akkaVersion).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-stream" % akkaVersion).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-http"   % akkaHttpVersion).cross(CrossVersion.for3Use2_13)
    )
  )
  .dependsOn(spoonbill)

lazy val pekko = project
  .in(interop / "pekko")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-pekko",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "reactive-streams-tests",
    Test / unmanagedResourceDirectories += (LocalRootProject / baseDirectory).value / "modules" / "http" / "src" / "test" / "resources",
    libraryDependencies ++= Seq(
      "org.apache.pekko" %% "pekko-actor"          % pekkoVersion,
      "org.apache.pekko" %% "pekko-stream"         % pekkoVersion,
      "org.apache.pekko" %% "pekko-http"           % pekkoHttpVersion,
      "org.apache.pekko" %% "pekko-stream-testkit"  % pekkoVersion     % Test,
      "org.apache.pekko" %% "pekko-http-testkit"    % pekkoHttpVersion % Test,
      "org.apache.pekko" %% "pekko-actor-typed"     % pekkoVersion     % Test,
      "org.apache.pekko" %% "pekko-persistence"     % pekkoVersion     % Test
    )
  )
  .dependsOn(spoonbill)

lazy val zioHttpRuntime = project
  .in(interop / "zio-http-runtime")
  .settings(commonSettings*)
  .settings(ZioHttpRuntime.settings)

lazy val zioHttp = project
  .in(interop / "zio-http")

  .settings(commonSettings*)
  .settings(
    normalizedName                   := "spoonbill-zio-http",
    description := "Spoonbill integration with the bounded ZIO HTTP runtime"
  )
  .dependsOn(spoonbill, web, zio2, zio2Streams, zioHttpRuntime)

lazy val slf4j = project
  .in(interop / "slf4j")

  .settings(commonSettings*)
  .settings(
    normalizedName                    := "spoonbill-slf4j",
    libraryDependencies += "org.slf4j" % "slf4j-api" % "1.7.25"
  )
  .dependsOn(effect)

lazy val ce2 = project
  .in(interop / "ce2")

  .settings(commonSettings*)
  .settings(
    normalizedName                         := "spoonbill-ce2",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "remote-state-manager-tests",
    libraryDependencies += "org.typelevel" %% "cats-effect" % ce2Version
  )
  .dependsOn(effect % "compile->compile;test->test", spoonbill % "test->compile")

lazy val ce3 = project
  .in(interop / "ce3")

  .settings(commonSettings*)
  .settings(
    normalizedName                         := "spoonbill-ce3",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "remote-state-manager-tests",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "render-timers-tests",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "extension-runtime-tests",
    libraryDependencies += "org.typelevel" %% "cats-effect" % ce3Version
  )
  .dependsOn(effect % "compile->compile;test->test", spoonbill % "test->compile", http % "test->compile")

lazy val monix = project
  .in(interop / "monix")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-monix",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "remote-state-manager-tests",
    libraryDependencies ++= List(
      "io.monix" %% "monix-eval"      % monixVersion,
      "io.monix" %% "monix-execution" % monixVersion
    )
  )
  .dependsOn(effect % "compile->compile;test->test", spoonbill % "test->compile")

lazy val zio = project
  .in(interop / "zio")
  // The shared transition test exercises a running page on both ZIO versions.
  .dependsOn(spoonbill % "test->compile")

  .settings(commonSettings*)
  .settings(
    normalizedName                   := "spoonbill-zio",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "zio-error-mapping-tests",
    libraryDependencies += "dev.zio" %% "zio" % zioVersion
  )
  .dependsOn(effect % "compile->compile;test->test", http % "test->compile")

lazy val zio2 = project
  .in(interop / "zio2")

  .settings(commonSettings*)
  .settings(
    normalizedName := "spoonbill-zio2",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "remote-state-manager-tests",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "zio-error-mapping-tests",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "render-timers-tests",
    Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "extension-runtime-tests",
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio"               % zio2Version,
      "dev.zio" %% "zio-test"          % zio2Version % Test,
      "dev.zio" %% "zio-test-sbt"      % zio2Version % Test,
      "dev.zio" %% "zio-test-magnolia" % zio2Version % Test
    ),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
  )
  .dependsOn(effect % "compile->compile;test->test", spoonbill)

lazy val zioStreams = project
  .in(interop / "zio-streams")

  .settings(commonSettings*)
  .settings(
    normalizedName                   := "spoonbill-zio-streams",
    libraryDependencies += "dev.zio" %% "zio-streams" % zioVersion
  )
  .dependsOn(effect, zio)

lazy val zio2Streams = project
  .in(interop / "zio2-streams")

  .settings(commonSettings*)
  .settings(
    normalizedName                   := "spoonbill-zio2-streams",
    libraryDependencies += "dev.zio" %% "zio-streams" % zio2Version
  )
  .dependsOn(effect, zio2)

lazy val fs2ce2 = project
  .in(interop / "fs2-ce2")

  .settings(commonSettings*)
  .settings(
    normalizedName                  := "spoonbill-fs2-ce2",
    libraryDependencies += "co.fs2" %% "fs2-core" % fs2ce2Version
  )
  .dependsOn(effect, ce2)

lazy val fs2ce3 = project
  .in(interop / "fs2-ce3")

  .settings(commonSettings*)
  .settings(
    normalizedName                  := "spoonbill-fs2-ce3",
    libraryDependencies += "co.fs2" %% "fs2-core" % fs2ce3Version
  )
  .dependsOn(effect, ce3)

lazy val scodec = project
  .in(interop / "scodec")

  .settings(commonSettings*)
  .settings(
    normalizedName                      := "spoonbill-scodec",
    libraryDependencies += "org.scodec" %% "scodec-bits" % scodecVersion
  )
  .dependsOn(bytes)

// Examples

lazy val simpleExample = (project in examples / "simple")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("SimpleExample"))
  .dependsOn(akka)

lazy val routingExample = project
  .in(examples / "routing")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("RoutingExample"))
  .dependsOn(akka)

lazy val gameOfLifeExample = project
  .in(examples / "game-of-life")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("GameOfLife"))
  .dependsOn(akka)

lazy val formDataExample = project
  .in(examples / "form-data")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("FormDataExample"))
  .dependsOn(akka)

lazy val `file-streaming-example` = project
  .in(examples / "file-streaming")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("FileStreamingExample"))
  .settings(Test / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "misc" / "render-timers-tests")
  .dependsOn(akka, monix)

lazy val delayExample = project
  .in(examples / "delay")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("DelayExample"))
  .dependsOn(akka)

lazy val focusExample = project
  .in(examples / "focus")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("FocusExample"))
  .dependsOn(akka)

lazy val webComponentExample = project
  .in(examples / "web-component")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("WebComponentExample"))
  .dependsOn(akka)

lazy val componentExample = project
  .in(examples / "component")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("ComponentExample"))
  .dependsOn(akka)

lazy val akkaHttpExample = project
  .in(examples / "akka-http")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("AkkaHttpExample"))
  .dependsOn(akka)

lazy val pekkoHttpExample = project
  .in(examples / "pekko-http")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("PekkoHttpExample"))
  .dependsOn(pekko)

lazy val zioHttpExample = project
  .in(examples / "zio-http")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("ZioHttpExample"))
  .dependsOn(zio2, zioHttp)

lazy val catsEffectExample = project
  .in(examples / "cats")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("CatsIOExample"))
  .dependsOn(ce3, akka)

lazy val zioExample = project
  .in(examples / "zio")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("ZioExample"))
  .dependsOn(zio2, standalone, testkit % Test)

lazy val monixExample = project
  .in(examples / "monix")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("MonixExample"))
  .dependsOn(monix, akka)

lazy val eventDataExample = project
  .in(examples / "event-data")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("EventDataExample"))
  .dependsOn(akka)

lazy val evalJsExample = project
  .in(examples / "evalJs")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("EvalJsExample"))
  .dependsOn(akka)

lazy val contextScopeExample = project
  .in(examples / "context-scope")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("ContextScopeExample"))
  .dependsOn(akka)

lazy val extensionExample = project
  .in(examples / "extension")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(mainClass := Some("ExtensionExample"))
  .dependsOn(akka)

lazy val browserAuthExample = project
  .in(examples / "browser-auth")
  .disablePlugins(HeaderPlugin)
  .settings(exampleSettings*)
  .settings(
    libraryDependencies += "org.postgresql" % "postgresql" % "42.7.13",
    mainClass := Some("example.browserauth.Main")
  )
  .dependsOn(pekko, securityJdbc, ce3)

// Misc

lazy val `performance-benchmark` = project
  .in(misc / "performance-benchmark")
  .disablePlugins(HeaderPlugin)
  .settings(commonSettings)
  .settings(dontPublishSettings*)
  .settings(
    run / fork := true,
    libraryDependencies ++= Seq(
      ("com.typesafe.akka" %% "akka-http"        % akkaHttpVersion).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-stream"      % akkaVersion).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-actor"       % akkaVersion).cross(CrossVersion.for3Use2_13),
      ("com.typesafe.akka" %% "akka-actor-typed" % akkaVersion).cross(CrossVersion.for3Use2_13),
      "com.lihaoyi"        %% "ujson"            % "1.3.15"
    )
  )
  .dependsOn(spoonbill)

lazy val root = project
  .in(file("."))
  .disablePlugins(HeaderPlugin)
  .settings(dontPublishSettings*)
  .settings(name := "Spoonbill Project")
  .settings(
    publishedJarEntries := {
      val modules = Def.task {
        (normalizedName.value, publishArtifact.value, (Compile / packageBin / mappings).value.map(_._2))
      }.all(ScopeFilter(inAggregates(ThisProject, includeRoot = false))).value
      // Artifact names and JAR paths hold no quote or backslash; escape them anyway.
      def json(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      val objects = modules.collect { case (name, true, entries) =>
        s"""{"module":${json(name)},"entries":[${entries.sorted.map(json).mkString(",")}]}"""
      }.sorted
      val output = target.value / "published-jar-entries.json"
      IO.write(output, objects.mkString("[\n", ",\n", "\n]\n"))
      output
    }
  )
  .aggregate(
    core,
    spoonbill,
    securityJdbc,
    authTestkit,
    recoveryTestkit,
    storageTestkit,
    browserAuthExample,
    effect,
    web,
    http,
    standalone,
    testkit,
    bytes,
    webDsl,
    // Interop
    akka,
    pekko,
    ce2,
    ce3,
    monix,
    zio,
    zioStreams,
    zio2,
    zio2Streams,
    slf4j,
    scodec,
    fs2ce2,
    fs2ce3,
    zioHttpRuntime,
    zioHttp,
    // Examples
    simpleExample,
    routingExample,
    gameOfLifeExample,
    formDataExample,
    `file-streaming-example`,
    delayExample,
    focusExample,
    webComponentExample,
    componentExample,
    akkaHttpExample,
    pekkoHttpExample,
    contextScopeExample,
    eventDataExample,
    extensionExample,
    zioExample,
    monixExample,
    catsEffectExample,
    evalJsExample,
    zioHttpExample
  )
