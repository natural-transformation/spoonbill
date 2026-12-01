package example.browserauth

import avocet.Document
import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import scala.concurrent.ExecutionContext
import spoonbill.{ActionForms, Context, Router, SensitiveRegion}
import spoonbill.action.*
import spoonbill.auth.*
import spoonbill.core.auth.CeremonyId
import spoonbill.effect.Effect
import spoonbill.effect.syntax.*
import spoonbill.security.transaction.TransactionFailure
import spoonbill.server.{SessionAccessDenied, SessionMode, SpoonbillServiceConfig, StateLoader}

/**
 * Complete shared Scala UI; there is no application authentication JavaScript.
 */
final class Application[F[_]](val accounts: Accounts[F])(using F: Effect[F], ec: ExecutionContext) {
  private type Binding = Context.Binding[F, Page, Any]
  private val actions              = new Actions[F, Page, Principal]
  private val browser              = accounts.browser
  private def name(value: String)  = ActionName.parse(value).toOption.get
  private def field(value: String) = FieldName.parse(value).toOption.get
  private val invalidId            = ValidationCode.parse("invalid-identifier").toOption.get
  private val ceremonyInput = InputSchema
    .text(field("ceremony"), 36)
    .validate(invalidId)(value => scala.util.Try(UUID.fromString(value)).isSuccess)
    .map(value => CeremonyId(UUID.fromString(value)))
  private val passwordInput = ceremonyInput
    .zip(InputSchema.text(field("username"), 64))
    .zip(InputSchema.secret(field("password"), 256))
  private val factorInput = ceremonyInput.zip(InputSchema.secret(field("factor"), 6))
  private val replacementInput = InputSchema
    .text(field("securityChange"), 32)
    .validate(ValidationCode.parse("invalid-security-change").toOption.get)(value =>
      SecurityChange.values.exists(_.purpose == value)
    )
    .map(value => SecurityChange.values.find(_.purpose == value).get)
    .zip(InputSchema.secret(field("replacementPassword"), 256))
  private val onRejected: ActionRejection => StateUpdate[Page] = _ =>
    StateUpdate.Modify(_.copy(message = "This request was rejected. Recover this attempt or begin a new sign-in."))
  private val continuePublic = actions.public(
    name("example.continue-public"),
    InputSchema.text(field("continuation"), 256).map(PublicContinuation.fromText),
    PublicPolicy.allow[F, PublicContinuation]
  ) { (continuation, _) =>
    F.pure(
      UiOutcome.modify[Page](page =>
        page.copy(route = page.route.withContinuation(continuation), message = "Public continuation accepted.")
      )
    )
  }
  private def result(value: SignIn): UiOutcome[Page] = value match {
    case SignIn.Completed(receipt) => browser.complete(receipt)
    case SignIn.Challenge(id, reference) =>
      UiOutcome.modify(
        _.copy(
          ceremony = Some(id),
          challenge = Some(reference),
          recoveryPending = false,
          message = "Enter the factor for this original sign-in."
        )
      )
    case SignIn.Unresolved(id) =>
      UiOutcome.modify(
        _.copy(
          ceremony = Some(id),
          recoveryPending = true,
          message = "Recover this attempt without resubmitting credentials."
        )
      )
    case SignIn.Rejected(message) => UiOutcome.modify(_.copy(message = message))
  }
  private val begin = actions.public(name("example.begin"), InputSchema.empty, PublicPolicy.allow[F, Unit]) {
    (_, context) =>
      browser.begin(context).map {
        case Right(ceremony) =>
          UiOutcome.modify[Page](
            _.copy(
              ceremony = Some(ceremony.id),
              challenge = None,
              recoveryPending = false,
              message = "Sign-in started."
            )
          )
        case Left(_) => result(SignIn.Rejected("Sign-in could not be started."))
      }
  }
  private val password =
    actions.public(name("example.password"), passwordInput, PublicPolicy.allow[F, ((CeremonyId, String), Secret)]) {
      (input, context) =>
        val ((id, username), secret) = input
        browser.resume(context, id).flatMap {
          case Right(ceremony)           => secret.withValue(value => accounts.signIn(ceremony, username, value)).map(result)
          case Left(BrowserFailure.Used) => F.pure(result(SignIn.Unresolved(id)))
          case Left(_)                   => F.pure(result(SignIn.Rejected("Sign-in expired or was revoked.")))
        }
    }
  private val factor =
    actions.public(name("example.factor"), factorInput, PublicPolicy.allow[F, (CeremonyId, Secret)]) {
      (input, context) =>
        val (id, secret) = input
        browser.resume(context, id).flatMap {
          case Right(ceremony)           => secret.withValue(value => accounts.factor(ceremony, value)).map(result)
          case Left(BrowserFailure.Used) => F.pure(result(SignIn.Unresolved(id)))
          case Left(_)                   => F.pure(result(SignIn.Rejected("This challenge expired or was revoked.")))
        }
    }
  private val recover = actions.public(name("example.recover"), ceremonyInput, PublicPolicy.allow[F, CeremonyId]) {
    (id, context) =>
      browser.recover(context, id).map {
        case Right(BrowserRecovery.Committed(receipt)) => browser.complete(receipt)
        case Right(BrowserRecovery.NotCommitted) =>
          UiOutcome.modify[Page](
            _.copy(
              ceremony = None,
              challenge = None,
              recoveryPending = false,
              message = "This attempt did not commit. Begin a new sign-in."
            )
          )
        case Left(_) => result(SignIn.Rejected("This attempt is unavailable or expired."))
      }
  }
  private val increment = actions.authenticated(
    name("example.increment"),
    InputSchema.empty,
    ActionPolicy[F, Unit, Principal]((_, _) => F.pure(AccessDecision.Allowed))
  ) { (_, context) =>
    browser.currentView(context).flatMap {
      case Left(_) => F.pure(UiOutcome.noUpdate[Page])
      case Right(view) =>
        accounts.increment(view).map {
          case Right(count) =>
            UiOutcome.modify[Page](_.copy(counter = count, message = "Protected increment committed."))
          case Left(TransactionFailure.CommitUnknown | TransactionFailure.StorageFailure) =>
            UiOutcome.modify[Page](
              _.copy(mutationUnresolved = true, message = "The increment's disposition is unknown. Do not repeat it.")
            )
          case Left(_) => UiOutcome.modify[Page](_.copy(message = "The protected operation could not be confirmed."))
        }
    }
  }
  private val saveDraft = actions.authenticated(
    name("example.save-draft"),
    InputSchema.text(field("draft"), 4096).zip(InputSchema.text(field("selectedItem"), 64)),
    ActionPolicy[F, (String, String), Principal]((_, _) => F.pure(AccessDecision.Allowed))
  ) { case ((draft, selectedItem), _) =>
    F.pure(UiOutcome.modify[Page](_.copy(draft = draft, selectedItem = selectedItem, message = "Draft saved.")))
  }
  private val replace = actions.authenticated(
    name("example.replace-security"),
    replacementInput,
    ActionPolicy[F, (SecurityChange, Secret), Principal]((_, _) => F.pure(AccessDecision.Allowed))
  ) { case ((change, password), context) =>
    browser.beginReplacement(context, change.purpose).flatMap {
      case Left(_) => F.pure(UiOutcome.modify[Page](_.copy(message = "Security change could not be started.")))
      case Right(ceremony) =>
        browser.replacementInvocation(context).flatMap {
          case Left(_) => F.pure(UiOutcome.modify[Page](_.copy(message = "This session is no longer current.")))
          case Right(invocation) =>
            password.withValue(value => accounts.replace(ceremony, invocation, value)).map {
              case SessionReplacement.Completed(handoff) => browser.completeReplacement(handoff)
              case SessionReplacement.Unresolved(id)     => browser.recoverReplacementOutcome(id)
              case SessionReplacement.Rejected(message)  => UiOutcome.modify[Page](_.copy(message = message))
            }
        }
    }
  }
  private val revealRecovery = actions.authenticated(
    name("example.reveal-recovery"),
    InputSchema.empty,
    ActionPolicy[F, Unit, Principal]((_, _) => F.pure(AccessDecision.Allowed))
  ) { (_, context) =>
    browser.currentView(context).flatMap {
      case Left(_) => F.pure(UiOutcome.noUpdate[Page])
      case Right(view) =>
        browser.currentInvocation(context).flatMap {
          case Left(_) => F.pure(UiOutcome.noUpdate[Page])
          case Right(invocation) =>
            accounts.consumeRecovery(view, invocation).flatMap {
              case Right(Some(result)) => accounts.presentRecovery(result, context)
              case Right(None) =>
                F.pure(
                  UiOutcome
                    .modify[Page](_.copy(message = "No unused recovery codes remain. Regenerate to obtain new codes."))
                )
              case Left(TransactionFailure.CommitUnknown | TransactionFailure.StorageFailure) =>
                F.pure(
                  UiOutcome.modify[Page](
                    _.copy(message =
                      "Recovery-code consumption is uncertain. Regenerate to obtain new codes; do not retry disclosure."
                    )
                  )
                )
              case Left(_) =>
                F.pure(UiOutcome.modify[Page](_.copy(message = "Recovery codes are unavailable for this session.")))
            }
        }
    }
  }
  private def hidden(id: CeremonyId): Document.Node[Binding] =
    input(`type` := "hidden", avocet.dsl.html.name := "ceremony", value := id.value.toString)
  private def signIn(page: Page): Document.Node[Binding] = div(
    p("Synthetic accounts: alice / password, or bob / password and factor 123456."),
    page.ceremony.toSeq.map { id =>
      div(
        if (page.recoveryPending) p("The original attempt is awaiting recovery.")
        else if (page.challenge.nonEmpty)
          form(
            method := "post",
            action := "/no-http-proof-submission",
            ActionForms.onSubmit[F, Page, Any, (CeremonyId, Secret)](factor, onRejected),
            hidden(id),
            label("Factor", input(avocet.dsl.html.name := "factor", `type` := "password")),
            button("Verify factor")
          )
        else
          form(
            method := "post",
            action := "/no-http-proof-submission",
            ActionForms.onSubmit[F, Page, Any, ((CeremonyId, String), Secret)](password, onRejected),
            hidden(id),
            label("Account", input(avocet.dsl.html.name := "username", `type` := "text")),
            label("Password", input(avocet.dsl.html.name := "password", `type` := "password")),
            button("Sign in")
          ),
        form(
          method := "post",
          action := "/no-http-proof-submission",
          ActionForms.onSubmit[F, Page, Any, CeremonyId](recover, onRejected),
          hidden(id),
          button("Recover this attempt")
        )
      )
    },
    form(ActionForms.onSubmit[F, Page, Any, Unit](begin, onRejected), button("Begin sign-in"))
  )
  private def document(page: Page): Document.Node[Binding] = Html(
    head(title("Spoonbill browser authentication")),
    body(
      h1(page.route match {
        case PageRoute.Landing        => "Browser authentication"
        case PageRoute.Protected      => "Protected page"
        case PageRoute.Login(_)       => "Public login page"
        case PageRoute.Information(_) => "Public information page"
      }),
      page.route.continuation.toSeq.map { continuation =>
        form(
          id := "public-route-form",
          ActionForms.onSubmit[F, Page, Any, PublicContinuation](continuePublic, onRejected),
          input(avocet.dsl.html.name := "continuation", value := continuation.text),
          button("Keep continuation")
        )
      },
      p(page.message),
      page.account match {
        case None => signIn(page)
        case Some(account) =>
          div(
            p(s"Authenticated account: $account"),
            p(s"This view's last confirmed increment: ${page.counter}"),
            form(
              ActionForms.onSubmit[F, Page, Any, (String, String), Principal](saveDraft, browser.authority, onRejected),
              label("Selected item", input(avocet.dsl.html.name := "selectedItem", value := page.selectedItem)),
              label("Draft", textarea(avocet.dsl.html.name := "draft", page.draft)),
              button("Save draft")
            ),
            p(id := "saved-draft", s"Saved draft: ${page.draft}"),
            h2("Account security"),
            p("Synthetic factor enrollment uses 123456; replacement uses 654321."),
            form(
              method := "post",
              action := "/no-http-proof-submission",
              ActionForms.onSubmit[F, Page, Any, (SecurityChange, Secret), Principal](
                replace,
                browser.authority,
                onRejected
              ),
              label(
                "Security change",
                select(
                  avocet.dsl.html.name := "securityChange",
                  option(value := SecurityChange.RegenerateRecovery.purpose, "Regenerate recovery codes"),
                  option(value := SecurityChange.EnableFactor.purpose, "Enable factor"),
                  option(value := SecurityChange.ReplaceFactor.purpose, "Replace factor"),
                  option(value := SecurityChange.DisableFactor.purpose, "Disable factor")
                )
              ),
              label("Confirm password", input(avocet.dsl.html.name := "replacementPassword", `type` := "password")),
              button("Apply security change")
            ),
            form(
              ActionForms.onSubmit[F, Page, Any, Unit, Principal](revealRecovery, browser.authority, onRejected),
              button("Reveal recovery codes once")
            ),
            SensitiveRegion[Binding](RecoveryResults.region),
            p(
              "Recovery codes are consumed once. A lost response may require regeneration; delivery does not guarantee that you saw them."
            ),
            if (page.mutationUnresolved) p("This view has an unresolved protected mutation.")
            else
              form(
                ActionForms.onSubmit[F, Page, Any, Unit, Principal](increment, browser.authority, onRejected),
                button("Protected increment")
              ),
            a(href                                              := "/protected", "Open protected page"),
            form(ActionForms.nativeSubmit[F, Page, Any], method := "post", action := "/auth/logout", button("Sign out"))
          )
      },
      a(href := "/", "Public page")
    )
  )
  val config: SpoonbillServiceConfig[F, Page, Any] = SpoonbillServiceConfig(
    sessionMode = SessionMode.BrowserAuth(browser.bundle()),
    stateLoader = StateLoader[F, Page] { (_, request) =>
      PageRoute.fromPath.lift(request.pq) match {
        case None => F.fail(new SessionAccessDenied)
        case Some(route) =>
          browser.currentPrincipal(request).flatMap {
            case Right(current) =>
              current.fold(F.pure(0))(accounts.currentCount).map { count =>
                Page(
                  account = current.map(_.name),
                  route = route,
                  counter = count
                )
              }
            case Left(_) => F.fail(new SessionAccessDenied)
          }
      }
    },
    document = document,
    router = Router[F, Page](
      fromState = { case page => page.route.toPath },
      toState = PageRoute.fromPath.andThen(route => page => F.pure(page.copy(route = route)))
    )
  )
}
