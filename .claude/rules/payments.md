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
- The bank-debit price is guarded at CAPTURE, never at Stripe (owner's decision 2026-12-09): a re-price sends the
  amount only. `allowed_payment_method_types` gets a 400 on our intents (created with `automatic_payment_methods`),
  and explicit `payment_method_types` was rejected because it takes the methods away from the org's dashboard. A
  method other than `Payment.pricedForMethod` paying the total is HELD (`PaymentCommands.wrongMethodReason`),
  never recorded; `docs/payments.md`, "A card at the bank price is held at capture".
