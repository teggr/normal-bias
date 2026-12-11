# Personal iPhone release through Codename One, TestFlight and CarPlay

Saved 2026-12-11 for later implementation. The goal is a private beta on Robin’s iPhone using a personally controlled Apple Developer Program membership and Codename One cloud signing. TestFlight builds last up to 90 days, replacing the weekly free-signing cycle. Prepare build requests on a personal computer or private CI runner so release credentials stay off the current laptop. Continue using the service at `music.rebelcraft.dev` over Tailscale. VPS migration and public App Store release are separate work. [Apple TestFlight](https://developer.apple.com/testflight/) · [Codename One signing guide](https://www.codenameone.com/developer-guide/signing/)

## 1. Review ownership and naming

| Choice | Decision and timing |
| --- | --- |
| Publisher | Before enrolment, decide whether Robin’s legal name is suitable as the public developer name. Individual membership uses that name. If a brand such as Rebelcraft should be the publisher, resolve organisation eligibility first. Apple lists individual membership at US$99 per year or local equivalent. [Enrolment](https://developer.apple.com/help/account/membership/program-enrollment/) · [Developer name](https://developer.apple.com/help/app-store-connect/create-an-app-record/set-your-developer-name) |
| Bundle ID | Review the demo’s `dev.normalbias.client` and confirm availability on the chosen personal team before requesting CarPlay. The first build upload, including TestFlight, fixes the ID for the app record. [Apple bundle ID rules](https://developer.apple.com/documentation/xcode/changing-the-bundle-identifier) |
| Internal SKU | Choose a durable value before creating the App Store Connect record. Apple locks the SKU at creation and keeps it hidden from customers. [Apple app information](https://developer.apple.com/help/app-store-connect/reference/app-information/app-and-compliance-information/) |
| Product name and artwork | Normal Bias is the working title, subject to availability. The store name can change when the version is editable. The installed label, icon and cassette artwork can change with a new build. [Apple app information](https://developer.apple.com/help/app-store-connect/reference/app-information/app-and-compliance-information/) |

## 2. Verify the cloud build before choosing a subscription

- Identify and record the release commit. The accepted iPhone trial covered audio playback, background and locked playback, and Siri recovery, but the installed revision was never established. Reconcile that behaviour with the separate CarPlay prototype. See the [iPhone trial record](project-brief.md) and the prototype notes in Git via `git show f3ff81a:docs/carplay-poc.md`.
- Confirm which Codename One tier supports the entire Maven 7.0.282 workflow: pinned cloud build, custom Apple distribution profile and direct submission to internal TestFlight. The pricing page advertised five automated beta submissions per month on Basic, while the iOS guide described the TestFlight build option as Pro-only. Confirm the tier and price before purchase. [Pricing](https://codenameone.com/pricing/) · [iOS builds](https://www.codenameone.com/developer-guide/working-with-ios/) · [Store submission](https://codenameone.com/developer-guide/app-store-submission/)
- Establish how the personal runner supplies signing files and obtains the signed artifact for inspection. Verify that cloud generation reproduces the prototype’s CarPlay and phone scene configuration and reconnect fix. The prototype applied these fixes to locally generated output.

## 3. Obtain the CarPlay Audio grant and distribution profile

1. After deciding ownership and identifiers, enrol with the personal Apple Account, register the bundle ID and create the App Store Connect record with the chosen SKU.
2. Request CarPlay Audio for that App ID. Describe how listeners browse their self-hosted music library and play it through CarPlay’s audio templates and system controls. The previous trial account could not access the request form. Apple’s decision remains pending a request from the selected team. Cloud-build investigation can proceed during review. [CarPlay request](https://developer.apple.com/carplay/contact/)
3. After approval, enable CarPlay Audio on the App ID. Generate a custom App Store Connect distribution profile containing `com.apple.developer.carplay-audio`. Configure the personal Codename One account and runner with matching distribution credentials. Keep private keys, signing files and passwords outside Git. [Apple provisioning guide](https://developer.apple.com/documentation/carplay/preparing-your-ios-app-for-carplay-development)

## 4. Deliver and verify the beta

- **Before upload.** Inspect the signed artifact for bundle ID, personal team, version, build number and both phone and car scenes. Confirm that the signed app and embedded profile both carry the CarPlay Audio entitlement. Record the source commit and Codename One build ID.
- **On the iPhone.** Submit the build from the Codename One console to Beta. After Apple processes it, assign it to internal testing and install through TestFlight. Verify sign-in, browsing over Tailscale, audible playback, lock-screen controls and Siri interruption recovery. Reopen the app after day seven.
- **In a parked car.** Launch Normal Bias from the car screen, browse, start a track and operate the transport controls. Lock the phone, disconnect and reconnect. Verify audible output and access to the private service over the actual CarPlay connection.
- **For subsequent releases.** Document the working release procedure, profile renewal details and TestFlight expiry. Upload the next build before the 90-day window closes. Record actual phone and head-unit results in the [verification log](verification.md).

The publisher, bundle ID and SKU remain open. Apple entitlement approval, cloud compatibility and physical CarPlay acceptance are pending.
