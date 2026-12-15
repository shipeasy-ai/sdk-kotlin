package ai.shipeasy

import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Honor the signed DevTools override cookie for every `Client(user)` read inside
 * [block]. Pass the request's raw `Cookie` header (or just the `se_ov` value).
 * The cookie is verified ONCE here, against the project key Shipeasy served with
 * the flags; a missing/invalid/expired cookie (or no key served) means no
 * overrides, never an error. Pass the request's `X-Shipeasy-Overrides` header
 * as [overridesHeader] for APIs on a sibling subdomain (the `Cookie` header wins
 * per cookie name). Precedence: `overrideFlag(...)` > signed cookie >
 * normal evaluation. The scope is cleared when [block] returns or throws.
 *
 * Use this when you are not on a servlet stack (where [AnonIdFilter] already does
 * it). For coroutine code use the `suspend` variant [withRequestOverridesSuspend],
 * which keeps the scope across dispatcher switches.
 *
 * ```kotlin
 * withRequestOverrides(call.request.headers["Cookie"]) {
 *     Client(user).getFlag("new_checkout")
 * }
 * ```
 */
fun <T> withRequestOverrides(cookieHeader: String?, overridesHeader: String? = null, block: () -> T): T {
    // Overrides only matter to flags / experiments: with neither configured there
    // is nothing to verify, and the rules code is never loaded.
    val rules = currentEngine()?.rules ?: return block()
    val prev = rules.enterRequest(cookieHeader, overridesHeader)
    try {
        return block()
    } finally {
        rules.exitRequest(prev)
    }
}

/**
 * Suspend-friendly [withRequestOverrides] (a distinct name: same-name overloads are ambiguous for lambdas): the verified overrides travel with the
 * coroutine (`ThreadLocal.asContextElement`), so reads stay overridden after
 * `withContext(Dispatchers.IO)` or any other dispatch inside [block].
 */
suspend fun <T> withRequestOverridesSuspend(
    cookieHeader: String?,
    overridesHeader: String? = null,
    block: suspend () -> T,
): T {
    val context = currentEngine()?.rules?.requestContext(cookieHeader, overridesHeader) ?: EmptyCoroutineContext
    return withContext(context) { block() }
}
