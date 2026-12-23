// End-to-end click latency harness. The same counter application is compiled
// against Spoonbill 1.1.1, the released 8.0.1, and the repository working tree.
// See README.md; prepare.sh writes target/local-classpath.txt first.
ThisBuild / scalaVersion := "3.3.9"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature")

val plainSources   = file("shared/plain").getAbsoluteFile
val guardedSources = file("guarded").getAbsoluteFile
// Working-tree-only sources: the concurrent-checks opt-in does not exist in 8.0.1.
val localOnlySources = file("local-only").getAbsoluteFile
val borrowedRoutes = file("borrowed-routes").getAbsoluteFile
val localServer = file("../../modules/spoonbill/src/main/scala/spoonbill/server/package.scala")
val localRoutes =
  if (localServer.isFile && IO.read(localServer).contains("PageStorage.openDefault"))
    file("managed-routes").getAbsoluteFile
  else borrowedRoutes
// Aliases for the core types that 12.0 moved, so the guarded sources compile
// against 8.0.1 too. Shared with the other benchmark preparers.
val before12Aliases = file("../performance-support/before-12/AuthAliases.scala").getAbsoluteFile
val sessionSupport = file("../performance-support").getAbsoluteFile
val localSessionLayout =
  if (file("../../modules/spoonbill/src/main/scala/spoonbill/server/SessionMode.scala").isFile) "session-mode"
  else "separate-session-fields"
val localPolicyLayout =
  if (file("../../modules/core/src/main/scala/spoonbill/core/auth/BrowserPolicy.scala").isFile) "browser-policy"
  else "configuration-fields"
val localVaultLayout =
  if (file("../../modules/spoonbill/src/main/scala/spoonbill/security/CredentialVault.scala").isFile) "credential-vault"
  else "jdbc-credential-vault"
val beforeOwnershipMode = file("before-ownership-mode").getAbsoluteFile
val localOwnershipLayout =
  if (file("../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcOwnershipMode.scala").isFile)
    file("ownership-mode").getAbsoluteFile
  else beforeOwnershipMode
val jdbcDrivers = Seq(
  "org.postgresql" % "postgresql" % "42.7.13",
  "com.zaxxer"     % "HikariCP"   % "5.1.0"
)

def variant(sources: File*) = Seq(Compile / unmanagedSourceDirectories ++= sources)

lazy val v1 = project
  .in(file("target/v1"))
  .settings(variant(plainSources, borrowedRoutes)*)
  .settings(libraryDependencies += "com.natural-transformation" %% "spoonbill-pekko" % "1.1.1")

lazy val v8 = project
  .in(file("target/v8"))
  .settings(variant(plainSources, guardedSources, borrowedRoutes)*)
  .settings(
    Compile / unmanagedSources ++= Seq(
      before12Aliases,
      beforeOwnershipMode / "SerialJdbc.scala",
      sessionSupport / "separate-session-fields" / "configureBrowser.scala",
      sessionSupport / "jdbc-credential-vault" / "vault.scala",
      sessionSupport / "configuration-fields" / "configuration.scala"
    ),
    libraryDependencies ++= Seq(
      "com.natural-transformation" %% "spoonbill-pekko"         % "8.0.1",
      "com.natural-transformation" %% "spoonbill-security-jdbc" % "8.0.1"
    ) ++ jdbcDrivers
  )

// Repository classes and their dependency jars, exported by prepare.sh.
lazy val local = project
  .in(file("target/local"))
  .settings(variant(plainSources, guardedSources, localOnlySources, localRoutes)*)
  .settings(
    Compile / unmanagedSources ++= Seq(
      localOwnershipLayout / "SerialJdbc.scala",
      localOwnershipLayout / "ConcurrentJdbc.scala",
      sessionSupport / localSessionLayout / "configureBrowser.scala",
      sessionSupport / localVaultLayout / "vault.scala",
      sessionSupport / localPolicyLayout / "configuration.scala"
    ),
    // Uncached: the listing is rewritten by prepare.sh, and sbt 2 would otherwise restore
    // an earlier classpath from its cache.
    Compile / unmanagedClasspath ++= Def.uncached {
      val converter = fileConverter.value
      val listing   = file("target/local-classpath.txt").getAbsoluteFile
      IO.read(listing).trim.split(java.io.File.pathSeparator).toSeq.distinct
        .map(path => Attributed.blank(converter.toVirtualFile(file(path).toPath): xsbti.HashedVirtualFileRef))
    },
    Runtime / unmanagedClasspath ++= (Compile / unmanagedClasspath).value,
    libraryDependencies ++= jdbcDrivers
  )

// sbt 2 prints classpaths as virtual references, so prepare.sh reads this line
// instead of `export`; the same task as in the repository build.
@transient lazy val printClasspath =
  taskKey[Unit]("Print the absolute runtime classpath on one line")

Runtime / printClasspath := Def.uncached {
  val converter = fileConverter.value
  println((Runtime / fullClasspath).value.map(entry => converter.toPath(entry.data).toAbsolutePath.toString)
    .mkString(java.io.File.pathSeparator))
}
