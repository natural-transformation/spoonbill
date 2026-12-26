scalaVersion := sys.props.getOrElse("spoonbill.scala.version", "3.3.9")

val spoonbillVersion = sys.props.getOrElse("spoonbill.version", "16.0.0-SNAPSHOT")

// The adapter compiles against the runtime alone. The fixture supplies
// PostgreSQL and the conformance laws from published test dependencies.
libraryDependencies ++= Seq(
  "com.natural-transformation" %% "spoonbill"                 % spoonbillVersion,
  "com.natural-transformation" %% "spoonbill-storage-testkit" % spoonbillVersion % Test,
  "com.natural-transformation" %% "spoonbill-security-jdbc"   % spoonbillVersion % Test,
  "org.postgresql"              % "postgresql"                 % "42.7.13"       % Test
)

@transient lazy val verifyKitGraph = taskKey[Unit]("Check the storage adapter's resolved Spoonbill modules")
verifyKitGraph := {
  val report = update.value
  val runtime = report.configurations.find(_.configuration.name == "compile").get.modules.map(_.module)
  require(runtime.exists(_.name == "spoonbill_3"), "The adapter must compile against the Spoonbill runtime")
  require(!runtime.exists(m => m.name == "spoonbill-storage-testkit_3" || m.name == "spoonbill-security-jdbc_3" ||
    m.organization == "org.scalatest" || m.organization == "org.postgresql"),
    "The storage kit, ScalaTest and PostgreSQL belong on the test classpath only")
  val modules = report.allModules.filter(module =>
    module.organization == "com.natural-transformation" &&
      (module.name == "spoonbill_3" || module.name.startsWith("spoonbill-")))
  val required = Set("spoonbill_3", "spoonbill-storage-testkit_3", "spoonbill-security-jdbc_3")
  require(required.subsetOf(modules.map(_.name).toSet), s"Missing storage artifacts in $modules")
  require(modules.forall(_.revision == spoonbillVersion), s"Expected Spoonbill $spoonbillVersion in $modules")
  streams.value.log.info(modules.map(m => s"${m.name}:${m.revision}").sorted.mkString("Adapter graph: ", ", ", ""))
}
