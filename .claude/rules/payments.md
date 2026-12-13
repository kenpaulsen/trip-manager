---
paths:
  - "trip/src/main/java/org/paulsens/trip/pay/**"
  - "trip/src/test/java/org/paulsens/trip/pay/**"
---

# Payments and money math (`pay/`)

Read `docs/payments.md` before touching processors, `Payment` or org money rules; lodging money fields follow
`docs/lodging.md`, "Price vs cost".

- PayPal SDK errors: `ErrorException.getMessage()` is the same fixed 422 reason for every error; read
  `getDetails()[].getIssue()` (falling back to the raw body), as `PayPalProcessor.isAlreadyCaptured` does. A test
  mock must use that real shape: an issue code placed in `getMessage()` passes the test and never matches in
  production.
- A method's price is guarded at CAPTURE (owner's decision 2026-12-09): a re-price sends the amount only.
  `allowed_payment_method_types` gets a 400 on our intents (created with `automatic_payment_methods`), and explicit
  `payment_method_types` was rejected because it takes the methods away from the org's dashboard. A method other
  than `Payment.pricedForMethod` paying the total at a HIGHER fee is HELD (`CaptureMethods.wrongMethodReason`), never
  recorded (one whose fee is the same or lower records: the owner, 2026-12-13), and so is a method with its own
  higher price paying the card estimate when the payer covers fees (2026-12-12);
  `docs/payments.md`, "A method at another method's price is held at capture".
- `PricedMethod` is THE list of methods an inline processor may take (2026-12-12, "The method allow-list"): a
  method missing from it, or off for the config, is excluded from the intent (`excluded_payment_method_types`,
  which only removes); one missing from the list the payment STARTED with (`Payment.allowedMethodTypes`; the config
  for an older payment) is refused at `/method` (409) and held at capture, by ONE test (`CaptureMethods.offers`).
  A new method goes into that enum with its
  price and default; the page and the apps read the allowed and own-priced lists from the started payment, so they
  need no change (their built-in list is only an older server's fallback).
- Step 1's rows are the allow-list's, never the processor's (`PayMethods`). What the organization's Stripe account
  and the amount's range actually allow is read off the created intent's computed `payment_method_types`
  (`StripeProcessor.presents`), never re-derived here: a missing pick cancels the intent and throws
  `PaymentProcessor.MethodNotOffered`, which `startPrepared` turns into the payer's step-1 message.
