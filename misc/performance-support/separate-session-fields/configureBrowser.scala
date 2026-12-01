package bench

import spoonbill.auth.BrowserAuthentication
import spoonbill.server.SpoonbillServiceConfig

def configureBrowser[F[_], S, P, M](
  browser: BrowserAuthentication[F, S, P],
  base: SpoonbillServiceConfig[F, S, M]
): SpoonbillServiceConfig[F, S, M] =
  browser.configure(base)
