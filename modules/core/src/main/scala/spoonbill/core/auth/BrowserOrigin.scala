package spoonbill.core.auth

/** The scheme of an allowed origin. */
enum OriginScheme {
  case Http, Https
}

/** Why a text is not an origin as a browser writes it. */
enum OriginError {

  /** The text is missing. */
  case Missing

  /** The text does not start with `https://` or `http://`. */
  case Scheme

  /** The host is no domain name, IPv4 address or IPv6 address in the form a browser writes. */
  case Host

  /** The port is empty, has a leading zero, is above 65535 or is the scheme's default. */
  case Port
}

/**
 * An origin exactly as a browser writes it in an `Origin` header: a scheme,
 * `://`, a host and an optional port, with nothing else. The text of a
 * browser origin is the only form of it, so two origins of one site are one
 * text, and a request's header is compared with it as a text.
 *
 *  - The scheme is `https` or `http`, in lower case.
 *  - The host is a domain name of labels of 1 to 63 lower-case letters, digits
 *    and hyphens, not starting or ending with a hyphen, at most 253 characters
 *    in all; or an IPv4 address of four decimal octets without leading zeros;
 *    or an IPv6 address in square brackets, in its shortest form. A host whose
 *    last label is a number, or `0x` and hex digits, is an IPv4 address or
 *    nothing, as a browser reads it. A label that starts with `xn--` is checked
 *    as ASCII only: its Punycode is not decoded.
 *  - The port is 1 to 65535, without a leading zero, and not the scheme's
 *    default (443 for `https`, 80 for `http`).
 *
 * A browser sends some origins that this refuses on purpose: a host with an
 * underscore or a last full stop, a label that starts or ends with a hyphen,
 * a label of more than 63 characters or a host of more than 253.
 */
final class BrowserOrigin private (val value: String) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it reads the text again and refuses what `parse` refuses.
  private val parts: BrowserOrigin.Parts =
    BrowserOrigin.read(value).getOrElse(throw new IllegalArgumentException("Not a browser origin"))

  def scheme: OriginScheme = parts.scheme

  /** The host as written: a domain name, an IPv4 address, or an IPv6 address in brackets. */
  def host: String = parts.host

  /** The port, when the text names one. A default port is never named. */
  def port: Option[Int] = parts.port

  /** `localhost`, `127.0.0.1` or `[::1]`: a host on the machine itself. */
  def isLoopback: Boolean = BrowserOrigin.loopbackHosts.contains(host)

  /**
   * Whether a configuration may allow this origin: with secure cookies every
   * HTTPS origin, without them only a loopback host, for local testing.
   */
  def allowedWith(secureCookies: Boolean): Boolean =
    if (secureCookies) scheme == OriginScheme.Https else isLoopback

  override def equals(other: Any): Boolean = other match {
    case that: BrowserOrigin => value == that.value
    case _                   => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value
}

object BrowserOrigin {
  private val loopbackHosts = Set("localhost", "127.0.0.1", "[::1]")

  /** The origin, or why the text is not one as a browser writes it. */
  def parse(value: String): Either[OriginError, BrowserOrigin] = read(value).map(_ => new BrowserOrigin(value))

  private final case class Parts(scheme: OriginScheme, host: String, port: Option[Int])

  // The rule, shared by `parse` and the constructor.
  private def read(value: String): Either[OriginError, Parts] =
    if (value == null) Left(OriginError.Missing)
    else
      schemeOf(value).toRight(OriginError.Scheme).flatMap { case (scheme, rest) =>
        authority(rest).flatMap { case (host, portText) =>
          if (!validHost(host)) Left(OriginError.Host)
          else portOf(scheme, portText).map(port => Parts(scheme, host, port))
        }
      }

  private def schemeOf(value: String): Option[(OriginScheme, String)] =
    if (value.startsWith("https://")) Some(OriginScheme.Https -> value.drop(8))
    else if (value.startsWith("http://")) Some(OriginScheme.Http -> value.drop(7))
    else None

  // The host, and the text after the colon that ends it, if any. An IPv6
  // address ends at its closing bracket; any other host at its first colon.
  private def authority(rest: String): Either[OriginError, (String, Option[String])] =
    if (rest.startsWith("[")) {
      // Without a closing bracket `indexOf` is -1, so `after` is the whole rest, which starts with
      // `[` and is refused below.
      val close = rest.indexOf(']')
      val after = rest.drop(close + 1)
      if (after.isEmpty) Right(rest -> None)
      else if (after.startsWith(":")) Right(rest.take(close + 1) -> Some(after.drop(1)))
      else Left(OriginError.Host)
    } else {
      val colon = rest.indexOf(':')
      if (colon < 0) Right(rest -> None) else Right(rest.take(colon) -> Some(rest.drop(colon + 1)))
    }

  // No port, or 1 to 65535 in decimal without a leading zero, other than the scheme's default.
  private def portOf(scheme: OriginScheme, text: Option[String]): Either[OriginError, Option[Int]] = text match {
    case None => Right(None)
    case Some(digits) =>
      decimal(digits)
        .filter(port => port <= 65535 && port != defaultPort(scheme))
        .map(Some(_))
        .toRight(OriginError.Port)
  }

  private def defaultPort(scheme: OriginScheme): Int = scheme match {
    case OriginScheme.Https => 443
    case OriginScheme.Http  => 80
  }

  // One to five decimal digits, the first not zero.
  private def decimal(digits: String): Option[Int] =
    Option.when(digits.nonEmpty && digits.length <= 5 && digits.head != '0' && digits.forall(isDigit))(digits.toInt)

  private def isDigit(unit: Char): Boolean    = '0' <= unit && unit <= '9'
  private def isHexDigit(unit: Char): Boolean = isDigit(unit) || ('a' <= unit && unit <= 'f')

  private def validHost(host: String): Boolean =
    if (host.startsWith("[")) ipv6(host.slice(1, host.length - 1))
    else if (endsInNumber(host)) ipv4(host)
    else domain(host)

  /** The labels of a text between full stops, empty ones included. */
  private def labels(text: String): Vector[String] = text.split("\\.", -1).toVector

  // A browser reads a host as an IPv4 address when its last label is a
  // number, or `0x` and hex digits (the URL Standard, "ends in a number").
  private def endsInNumber(host: String): Boolean = {
    val last = labels(host).last
    (last.nonEmpty && last.forall(isDigit)) || (last.startsWith("0x") && last.drop(2).forall(isHexDigit))
  }

  // Four decimal octets of 0 to 255, without leading zeros.
  private def ipv4(host: String): Boolean = {
    val octets = labels(host)
    octets.length == 4 && octets.forall(octet =>
      decimal(octet).exists(_ <= 255) || octet == "0"
    )
  }

  // Labels of 1 to 63 lower-case letters, digits and hyphens, not starting or ending with a
  // hyphen, and at most 253 characters in all.
  private def domain(host: String): Boolean =
    host.length <= 253 && labels(host).forall { label =>
      label.nonEmpty && label.length <= 63 && !label.startsWith("-") && !label.endsWith("-") &&
      label.forall(unit => ('a' <= unit && unit <= 'z') || isDigit(unit) || unit == '-')
    }

  // The text between the brackets: eight groups of 16 bits in the shortest form.
  private def ipv6(text: String): Boolean = ipv6Groups(text).exists(groups => canonicalIpv6(groups) == text)

  // Eight groups from colon-separated hex groups with at most one `::`. Any
  // spelling that reads as eight groups is read; the comparison with the
  // shortest form refuses every other spelling.
  private def ipv6Groups(text: String): Option[Vector[Int]] = text.indexOf("::") match {
    case -1 => hexGroups(text).filter(_.length == 8)
    case at =>
      for {
        head <- hexGroups(text.take(at))
        tail <- hexGroups(text.drop(at + 2))
        if head.length + tail.length <= 7
      } yield head ++ Vector.fill(8 - head.length - tail.length)(0) ++ tail
  }

  // Colon-separated groups of 1 to 4 lower-case hex digits; the empty text holds none.
  private def hexGroups(text: String): Option[Vector[Int]] =
    if (text.isEmpty) Some(Vector.empty)
    else
      text.split(":", -1).toVector.foldLeft(Option(Vector.empty[Int])) { (read, group) =>
        read.flatMap(groups =>
          Option.when(group.nonEmpty && group.length <= 4 && group.forall(isHexDigit))(groups :+ Integer.parseInt(group, 16))
        )
      }

  // The shortest form of the URL Standard: lower-case hex without leading
  // zeros, and the first longest run of two or more zero groups as `::`.
  private def canonicalIpv6(groups: Vector[Int]): String = {
    // How many zero groups start at each place. The first longest is always
    // where a run starts: a place inside a run has fewer after it.
    val runs = groups.indices.toVector.map(at => at -> groups.drop(at).takeWhile(_ == 0).length)
    val longest = runs.foldLeft(Option.empty[(Int, Int)]) { (found, run) =>
      if (run._2 >= 2 && found.forall(_._2 < run._2)) Some(run) else found
    }
    def written(part: Vector[Int]) = part.map(Integer.toHexString).mkString(":")
    longest match {
      case None                  => written(groups)
      case Some((start, length)) => written(groups.take(start)) + "::" + written(groups.drop(start + length))
    }
  }
}
