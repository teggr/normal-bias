# Normal Bias app icons

Selected direction: **06 — Tilted tape**, approved by Robin on 2026-12-01. The primary identity is a slightly tilted black ribbed cassette with a silver label, yellow rules, twin reel hubs and a dark tape window. No lettering appears inside the icon. Graphite remains the primary launcher background; the light version is a companion, not a theme change.

![Icon family](generated/preview.png)

## Asset map

| Location | Use |
| --- | --- |
| `source/cassette-foreground.png` | Transparent detailed tilted artwork; source for icons above 128px |
| `source/cassette-small.png` | Transparent upright simplified colour cassette; source for 64–128px icons |
| `source/cassette-mono.png` | Transparent upright monochrome cassette; source for 16–48px and all monochrome/themed exports |
| `generated/master/` | Opaque 1024px primary/light icons, upright colour companions and transparent upright white/dark monochrome marks |
| `generated/png/` | General 16–1024px PNG exports; 16/32/48 use the simplified mark |
| `generated/web/` | Three-frame ICO, PNG favicons, 180px Apple touch icon, 192/512px regular and maskable PWA icons |
| `generated/ios/AppIcon.appiconset/` | iPhone/iPad legacy slots plus 1024px marketing slot and Contents.json |
| `generated/android/` | 512px Play artwork; five launcher densities; adaptive foreground/background and API 33 monochrome resources |
| `../../client/common/icon.png` | Primary 512px compatibility input required by the pinned Codename One native builder; 1024px masters remain in generated/master |
| `../../client/common/src/main/resources/normal-bias-login.png` | 192px detailed cassette identity used on the shared login page |

The primary exports are square and opaque; platform masks supply outer corners. Transparent foreground/monochrome assets retain real alpha. The preview's rounded corners and masks are illustrations, not baked into production PNGs. White and dark monochrome exports use the same alpha geometry. Robin clarified on 2026-12-01 that only high-resolution detailed artwork should tilt. **16–48px: upright monochrome; 64–128px: upright simplified colour; above 128px: detailed tilted artwork.** Monochrome/themed marks remain upright at every size. Upright colour masters are supplied on light/dark backgrounds. General PNGs and explicit native catalog/resource slots select by final raster size.

Android adaptive content is fitted inside a 64dp diameter circle on its 108dp canvas, inside the documented 66dp safe circle. PWA maskable assets use their own centred circular safe-area fit. Legacy Android launchers follow the size policy above. Adaptive colour foregrounds select their source by the associated legacy launcher pixel size; themed layers stay upright at every density. In a native Android project, set `android:icon="@mipmap/ic_launcher"` and copy the resource tree; the versioned XML selects adaptive and monochrome layers where supported. These resource files are a handoff package; they are not injected into the pinned CN1 Android generator.

The iOS catalog is ready for a conventional Xcode image-set import. The pinned CN1 native builder requires a 512×512 input at `client/common/icon.png`; it generates initial platform sizes from this detailed master. `build-ios-trial.sh` then runs `prepare-ios-icons.py` to apply the approved 18-slot catalog to the generated local Xcode project, retaining upright small slots. Android alternate-asset integration remains separate. Do not overwrite generated Xcode output as a durable source change. This set supplies a conventional flat icon, not an Icon Composer layered document or hand-authored Liquid Glass appearance set. Light/monochrome companions are provided as reusable assets, not automatically selected iOS appearances.

## Regenerate

From repository root, using the Java 21 JDK:

```sh
java -Djava.awt.headless=true client/tools/ExportIcons.java
./client/build-web.sh
mkdir -p client/target/branding
python3 -m zipfile -c client/target/branding/normal-bias-icons.zip branding/icons
```

The Java exporter uses only the JDK. It packages existing source artwork deterministically: resizing, background compositing, monochrome tinting, safe-area placement and ICO/catalog/resource metadata. No AI call or credentials are needed to regenerate. All exported sizes are retained in the repository for review and reuse; the downloadable ZIP is an ignored local build artifact. Preserve the source PNGs and regenerate instead of editing individual output sizes.

The web preparation step copies `generated/web/`, sets explicit icon links and PWA icons, and includes them in the existing content-hashed app-shell cache. Clear local site data/use a fresh profile when checking a rebuild. The listening UI, controls and audio remain unchanged; the shared login page now uses the cassette identity resource mapped above.

## Verification and boundaries

See [verification](../../docs/verification.md) for actual build, export, serving and recording checks. Platform packaging does not establish App Store/Play acceptance, an installed iOS/Android launcher, a signed release or deployment. Regenerating these assets alone does not refresh a retained service or device; separately authorised local browser/simulator refreshes are recorded in verification.

Official references checked on 2026-12-01: [Apple app icons](https://developer.apple.com/design/human-interface-guidelines/app-icons/), [Xcode app-icon catalogs](https://developer.apple.com/documentation/xcode/configuring-your-app-icon), [Android adaptive icons](https://developer.android.com/develop/ui/compose/system/icon_design_adaptive). Current native appearance guidance and the pinned CN1 generator are separate capabilities.

Detailed artwork and monochrome source were generated with the built-in ImageGen tool. The accepted [prompts](source-generation.md) and selected [concept](../../docs/design/cassette-icon-concepts/06-tilted-tape.png) are preserved. Early textured/glowing monochrome attempts were discarded; the subsequent upright black-alpha source supersedes the initial tilted monochrome mark. The approved upright colour source is also included.
