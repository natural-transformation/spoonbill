package bench

import spoonbill.auth.BrowserAuthentication
import spoonbill.server.{SessionMode, SpoonbillServiceConfig}

def configureBrowser[F[_], S, P, M](
  browser: BrowserAuthentication[F, S, P],
  base: SpoonbillServiceConfig[F, S, M]
): SpoonbillServiceConfig[F, S, M] =
  base.copy(sessionMode = SessionMode.BrowserAuth(browser.bundle()))(base.executionContext)
