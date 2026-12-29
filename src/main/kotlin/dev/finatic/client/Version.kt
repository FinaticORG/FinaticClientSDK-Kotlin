// Hand-written (not generated).
package dev.finatic.client

/** SDK identity, sent as `X-Finatic-SDK: finatic-client-kotlin/<version>` on every request. */
object FinaticSdk {
    /** The SDK release. The release workflow refuses a tag that does not match it. */
    const val VERSION = "0.11.0"
    const val NAME = "finatic-client-kotlin"
    const val HEADER_NAME = "X-Finatic-SDK"
    const val HEADER_VALUE = "$NAME/$VERSION"
}
