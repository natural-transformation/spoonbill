package spoonbill.zio

import org.scalatest.flatspec.AnyFlatSpec

/** The zioEffectInstance example, compiled and run against both ZIO versions. */
private[zio] object ErrorMappingExample {
  import _root_.zio.{Runtime, ZIO}
  import spoonbill.effect.Effect

  enum MyError {
    case UserNotFound(id: Long)
    case Unexpected(e: Throwable)
  }
  final case class MyErrorException(error: MyError) extends Exception(error.productPrefix)

  type AppIO[A] = ZIO[Any, MyError, A]
  given zioEffect: Effect[AppIO] =
    spoonbill.zio.zioEffectInstance[Any, MyError](Runtime.default) {
      case MyErrorException(error) => error
      case e                       => MyError.Unexpected(e)
    } {
      case MyError.Unexpected(e) => e
      case error                 => MyErrorException(error)
    }
}

class ZioErrorMappingSpec extends AnyFlatSpec {
  import ErrorMappingExample.{AppIO, MyError, MyErrorException, zioEffect}
  import _root_.zio.ZIO

  "The zioEffectInstance example" should "let Spoonbill recover the original exception by class" in {
    val original = new IllegalStateException("missing view")
    val recovered = zioEffect.recover(zioEffect.fail[Throwable](original)) {
      case error: IllegalStateException => error
    }
    assert(zioEffect.run(recovered).exists(_ eq original))
  }

  it should "name the application error in the exception message without including its fields" in {
    val failed: AppIO[String] = ZIO.fail(MyError.UserNotFound(7))
    val message = zioEffect.recover(failed) { case error: MyErrorException => error.getMessage }
    assert(zioEffect.run(message) == Right("UserNotFound"))
  }

  it should "preserve an application error that Spoonbill catches and raises again" in {
    val original = MyError.UserNotFound(7)
    val failed: AppIO[Unit] = ZIO.fail(original)
    val raisedAgain = zioEffect.recoverF(failed) { case error => zioEffect.fail[Unit](error) }
    assert(zioEffect.run(raisedAgain.either) == Right(Left(original)))
  }
}
