# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.8.0](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0) (2026-12-19)


### Features

* **ai:** close the AI layer to the backend trust boundary ([#401](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/401)) ([#472](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/472)) ([0a58fe0](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/0a58fe0ed39493cb3718a621e2974b7e64a449a2))
* **ai:** enforce prompt locale parity with Turkish translations ([#433](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/433)) ([#517](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/517)) ([efe906c](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/efe906c293963c9bd7e05234a8cc76b77caadf9e))
* **ai:** propagate the prompt locale through jobs, the SPA and the registry ([#543](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/543)) ([#599](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/599)) ([8acf765](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/8acf765bf320d62236c3c04b88b2be8be0b0c537))
* **ai:** share budget, cache and jobs through Redis ([#408](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/408)) ([#480](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/480)) ([3407628](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/3407628dd6ab5b4cb0f16ba2eede6486c239cafb))
* **api:** return field-level validation errors in RFC 7807 ([#428](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/428)) ([#511](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/511)) ([9c7c3c6](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/9c7c3c6e739efd59f88f0f3f3226789b53784448))
* **config:** pin the actuator matrix per profile and test it ([#503](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/503)) ([52b1ce2](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/52b1ce2925276fe6a10afc60f9579691b7764d85))
* **eval:** add a live model-quality evaluation harness ([#489](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/489)) ([a4aae1f](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/a4aae1fbe3af64560bbc8de853a23e32687aa79d)), refs [#415](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/415)
* **frontend:** add a coverage gate and component contract tests ([#490](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/490)) ([a6b2f26](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/a6b2f26fb4f540f73a12fab8ac235c0dcc318c03))
* **frontend:** replace the AWAP wordmark with the brand logo ([#470](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/470)) ([ec88c29](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ec88c294c1c085350e6dc5ea3b67f0a915694ea6))
* **frontend:** silence production API logs and emit sampled telemetry ([#429](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/429)) ([#512](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/512)) ([8ce9eaf](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/8ce9eaf7eee98305bac7845747b2b1def8c83d35))
* **identity:** add refresh-token families with reuse detection ([#499](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/499)) ([ebba8b0](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ebba8b037104fcd54086c7d8519c808497c49210)), refs [#423](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/423)
* **identity:** deliver the signup verification e-mail ([#571](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/571)) ([f72186d](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/f72186df193d783e924ad4e59bac5ba4669c5eca)), refs [#522](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/522)
* **identity:** enforce the password policy server-side and upgrade to Argon2id ([#498](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/498)) ([4db6b79](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/4db6b7963b38fb708bd1db6581d610ec2da5445a))
* **identity:** harden the public tenant signup funnel ([#500](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/500)) ([fd837e8](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/fd837e832265764d5f54a885b427d34a8708a380))
* **identity:** make concurrent refresh strictly idempotent ([#583](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/583)) ([7142876](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/7142876bf4db3c7b79572ee0979a3c59056b419e))
* **identity:** revoke access tokens when a refresh family is compromised ([#572](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/572)) ([e829712](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/e829712d11fa740eed14957e99d6b45c0fa408f2)), refs [#523](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/523)
* **identity:** separate pre-tenant signup rejections in the audit trail ([#586](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/586)) ([098775e](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/098775e30d7e70bc5e9ee1bb5049e46057703011))
* **identity:** ship Phase 3 enterprise SSO, chat channels and compliance runbooks ([#610](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/610)) ([ff5aa19](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ff5aa1925fc93ba6c59698e398ef42eaaf871936))
* **infra:** harden the Kubernetes workloads for production ([#406](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/406)) ([#478](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/478)) ([67ec7cb](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/67ec7cb1ba2c7df40a67f5978bd8b6ff82e4dc23))
* **infra:** run containers as non-root with container-aware sizing ([#407](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/407)) ([#479](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/479)) ([8f6f4ad](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/8f6f4add7b8f83c007a5c60711aeda24bc527da3))
* **k8s:** ship the dependency layer and keep the HPA the only replica owner ([#420](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/420)) ([#494](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/494)) ([442e54c](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/442e54c976e47440cf3253116e1848d71a6095ec))
* **knowledge:** add an optional learned embedding provider (ADR-0021 Option B) ([#605](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/605)) ([7b029ec](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/7b029eccc1c1c37e49d88ab01b09df737ffbc350))
* **knowledge:** run the lexical_vector migration on a real cluster and keep the evidence ([#542](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/542)) ([#598](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/598)) ([547e587](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/547e587dffa3304eb759b3539fe1d1825b6aaa93))
* **observability:** make production metrics scrapeable ([#409](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/409)) ([#482](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/482)) ([13a430b](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/13a430bf0d8bc7d7897164b887bedd15ddacfcec))
* **openapi:** enforce OpenAPI-first with generated frontend types ([#412](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/412)) ([#485](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/485)) ([9db220d](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/9db220dbc1934d6348d32982d2400e4d53bcc594))
* **script:** interrupt the sandbox parser and expose leak metrics ([#430](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/430)) ([#513](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/513)) ([4fcde44](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/4fcde446b0d19c23f9923230e3631bc980a1513e))
* **security:** block plain-text secrets in the pre-commit hook ([#606](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/606)) ([#608](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/608)) ([fcd3024](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/fcd30242bee05e7569faaf6a74a2c083d429aa33))
* **security:** remove committed dev secrets and widen gitleaks ([#419](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/419)) ([#493](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/493)) ([792206f](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/792206f6feb9a9a207038fae6788083a4fef7d67))
* **tasks:** enforce object-level authorization for tasks and approvals ([#400](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/400)) ([#471](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/471)) ([3d2ed93](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/3d2ed9319ea3261b0e1dbe1f8eedb06ad23aa84a))


### Bug Fixes

* **ai:** replace substring intent matching with scored classifier ([#487](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/487)) ([bcf385b](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/bcf385b99c84a902ca93e786d2f2cf903045907d)), refs [#413](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/413)
* **ai:** turn guardrails into structural defences ([#488](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/488)) ([ec2d92e](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ec2d92e88e138aaffd800f2c8b38acd5b0ed02c6)), refs [#414](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/414)
* **auth:** harden the JWT lifecycle with claims and revocation ([#405](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/405)) ([#476](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/476)) ([6bc1ee4](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/6bc1ee4b2b2d382f9c306cd5448f2cc0e1ff5d12))
* **auth:** require CSRF on the refresh endpoint ([#403](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/403)) ([#474](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/474)) ([ba8f964](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ba8f964d9c4d74e51489cc0b5070ff9b5e56a819))
* **auth:** revoke the session and clear every cookie on logout ([#402](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/402)) ([#473](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/473)) ([e676993](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/e6769938c79273968b6cc92ee81309de710c5323))
* **auth:** trust X-Forwarded-For only from configured proxies ([#404](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/404)) ([#475](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/475)) ([a038dce](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/a038dcee6d5abb5ae461f1d564b2d36860786a5a))
* **ci:** force Maven to re-check artifacts cached as failed ([#465](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/465)) ([969176c](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/969176cd90d4295422f23bd14332919d4a7b255a))
* **copilot:** bind every high-risk confirmation to a server-issued proposal ([#536](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/536)) ([#593](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/593)) ([7bcb4c2](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/7bcb4c293da5782ebca9d9b971a3a097131adffd))
* **deps:** update backend-maven ([#496](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/496)) ([7b7c8c4](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/7b7c8c4f4bd96e55e3584e26e2ccaec2b141698f))
* **deps:** update dependency langgraph to v1.2.25 ([#495](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/495)) ([45ed334](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/45ed3343d3196a38ed43d49031e6447b23354612))
* **deps:** update dependency langgraph to v1.3.3 ([#611](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/611)) ([ca04bfd](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/ca04bfd70adb228f7f35615eca071e36c6341178))
* **deps:** update dependency langgraph to v1.3.4 ([#559](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/559)) ([37baaa1](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/37baaa1b9f47555651629c62d9002dd6ecc7287d))
* **deps:** update frontend-npm ([#504](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/504)) ([6c333b0](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/6c333b0b59947d72eb2529ddd8c20ee799d4206b))
* **deps:** update frontend-npm to v16.4.6 ([#507](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/507)) ([e75beeb](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/e75beebffa75d129588f5f56dbe5632a9a4265f6))
* **deps:** update protobuf-java-util to v4.37.0 ([#574](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/574)) ([960e9ad](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/960e9adb78b1ae32c6624855b7e091c42e6eba9e))
* **engine:** replay or 409 on idempotent workflow-start race ([#411](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/411)) ([#484](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/484)) ([571c1ab](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/571c1ab1a38f0b2d2c3eb2d9b1a0c4c89ef4c087))
* **engine:** run SpEL validation at evaluation time and bound the executor ([#491](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/491)) ([5955033](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/5955033af9150c1f55869af0ebd8205e650008fc))
* **infra:** repair local stack startup and add progress reporting ([#469](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/469)) ([2cecb47](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/2cecb475531ddd78a61e1cef9ab4f6cda6aa1f90))
* **load-test:** seed a password the signup policy accepts ([#509](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/509)) ([e135259](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/e1352594b84b7a78ccd8db3f6924d0ae490380ec))
* **observability:** keep the correlation ID from the response to the error state ([#537](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/537)) ([#594](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/594)) ([d2bc189](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/d2bc1891afda26bf6d7bd3b06c567c8eb8c33f5e))
* **script:** count abandoned sandbox workers only when the interrupt was ignored ([#538](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/538)) ([#595](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/595)) ([c671767](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/c671767561c4d8ceb99cd8902b149f621b75d052))
* **test:** make the interrupted SpEL evaluation test deterministic ([#570](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/570)) ([a5ac12e](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/a5ac12eb0ac76312e8ebaaad0a69c2854c7a8b43)), refs [#521](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/521)
* **test:** make the SpEL interrupt mapping test deterministic ([#508](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/508)) ([7fca405](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/7fca405fbe128954e153a61d18b240fbc6814fb4))
* **test:** wait for this evaluation's counter delta, not a global zero ([#510](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/510)) ([2ebc227](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/2ebc22744d65c3d79cffe6ff0dff3c560d3e7ea6))
* **webhook:** pin the resolved SSRF address and complete the IPv6 block list ([#418](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/418)) ([#492](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/492)) ([affcff5](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/affcff56160c63ce9fe3f6787faeaeff93979230))

## [1.7.1](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.0...v1.7.1) (2026-11-27)


### Bug Fixes

* **deps:** patch the transitive security advisories reported by Dependabot ([#454](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/454)) ([551dff4](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/551dff45cafac435799b1aeb3115fa0c6a57f978))

## [1.7.0](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.6.0...v1.7.0) (2026-11-27)


### Features

* **copilot:** persist conversations, turns and HITL approvals server-side ([#373](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/373)) ([#396](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/396)) ([f24e05f](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/f24e05f0a9a6b6814e784c60941ba3538bc46cb4))
* **copilot:** stream versioned answer frames with true TTFT and cancellation ([#374](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/374)) ([#397](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/397)) ([1f0d1f0](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/1f0d1f0f3a5d443db60d7a50c306a62df578ecd9))
* **copilot:** stream versioned answer frames with true TTFT and cancellation ([#374](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/374)) ([#397](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/397)) ([84ce414](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/84ce4149bcf8a7e75a80facc8e8052c56a4fe7b0))
* **dashboard:** surface pending work, SLA risk, activity and trend ([#364](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/364)) ([#384](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/384)) ([31dc266](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/31dc26633c7c7d302b0777fea53ef5721f05f9d4))
* **documents:** resumable multipart uploads with checksum verification ([#372](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/372)) ([#395](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/395)) ([72da2da](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/72da2da4fe586e5d0118d2274d69b64a35a0c013))
* **forms:** persist immutable form schema snapshots ([#370](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/370)) ([#393](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/393)) ([bc15c7e](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/bc15c7e39fd7a568914e514fef46831015a2e132))
* **observability:** surface real-user vitals, alert on regressions and gate releases ([#375](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/375)) ([#398](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/398)) ([81ee10d](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/81ee10d418b5789abc15f7cd3e632c0bb14b89ab))
* **release:** execute the canary and rollback drill ([#367](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/367)) ([#390](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/390)) ([e00d5b4](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/e00d5b489262873781f61f0d9ff84906470c7d7b))
* **tasks:** task comments, attachments and a unified activity stream ([#371](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/371)) ([#394](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/394)) ([055fd04](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/055fd041216f6725d739f4282b080691b44fc22b))
* **workflow:** round-trip BPMN diagram interchange geometry ([#368](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/368)) ([#391](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/391)) ([d84c1a8](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/d84c1a8c0201eaf506df2d3fdeb027fe55ed1745))
* **workflows:** add designer empty-state onboarding ([#361](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/361)) ([#381](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/381)) ([63f9da4](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/63f9da414ecc4b9555285cadeba76f6f4fcc3fbb))
* **workflows:** migrate designer controls to the design system ([#359](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/359)) ([#379](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/379)) ([25131d2](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/25131d2d748c7a5a5b354b6d58a753733fd02315))
* **workflow:** update drafts in place with optimistic concurrency ([#369](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/369)) ([#392](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/392)) ([45e9766](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/45e97660689bcc59a35f0a04b2629fd8eb79a3fc))


### Bug Fixes

* **i18n:** render plural-aware work item and result counts ([#358](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/358)) ([#377](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/377)) ([31a60c2](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/31a60c2283cf32bf369d21ac5ef72da554d7ac1f))
* **shell:** fail closed when the role cookie is missing ([#362](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/362)) ([#382](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/382)) ([4c0eb37](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/4c0eb37dfd1414bbd42b7d1b1bf374c562a61106))
* **tasks:** hide row selection labels to stop inbox overlap ([#357](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/357)) ([#376](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/376)) ([dad969d](https://github.com/awap-platform/ai-native-workflow-automation-platform/commit/dad969deae994a7a4c8d3d9d0b81c1ace2b7baaa))

## [1.6.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.5.0...v1.6.0) (2026-11-22)


### Features

* **analytics:** implement phase 8 analytics and admin/idm console ([#354](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/354)) ([2f2306c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/2f2306c591e04c1fbfb42d0a575c7a4edc64e106))
* **auth:** implement phase 2 onboarding, sign-in and tenant flows ([#347](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/347)) ([e2f98ff](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/e2f98ffa7d9b7394fa4a9bf9e63f4956f8b108b2))
* **copilot:** implement phase 9 ai copilot experience ([#355](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/355)) ([83ef9a3](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/83ef9a36919f21849213118808d2f37cee2e2c51))
* **documents:** implement phase 7 documents, notifications and templates ([#353](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/353)) ([a9c2705](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/a9c27051dc42283b2194587830d3aca50e76145a))
* **forms:** implement phase 6 form builder and form filling ([#352](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/352)) ([42e92cd](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/42e92cd5cbe3a13b90b6ea1ea42438d2ef2d2c05))
* **instances:** implement phase 4 workflow catalogue and instance monitor ([#350](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/350)) ([ec082b1](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ec082b1e0947b7b05e3cb34c203e47a1891e433c))
* **release:** implement phase 10 accessibility, performance and release readiness ([#356](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/356)) ([871269a](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/871269a5aa0b810669a4e5d074f573c9e3d33e25))
* **tasks:** implement phase 3 work item inbox and 360 detail ([#348](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/348)) ([3f854ed](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3f854edac40e214f9c4850b2842dffa46566271f))
* **ui:** implement phase 0 stabilization, CSP hardening and measurement gates ([#344](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/344)) ([6f90cb5](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/6f90cb52958b19d0e9355bfca69069b9ac23936a))
* **ui:** implement phase 1 design system and app shell ([#346](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/346)) ([02e55a9](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/02e55a9913c87196847e1e6ac1ed4e760905d7e8))
* **workflows:** implement phase 5 designer parity and workflow creation ([#351](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/351)) ([028f8c3](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/028f8c32aa3d06eb0dd33f5dd11e8db135dd8d7a))

## [1.5.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.4.0...v1.5.0) (2026-11-17)


### Features

* **ai:** add a provider-neutral semantic guardrail layer ([#299](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/299)) ([#332](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/332)) ([e311c14](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/e311c146a2c7a49acb92e95a23a3d744b04f1ec1))
* **ai:** make model routing budget and latency aware ([#300](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/300)) ([#333](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/333)) ([d014121](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d01412193ae3c4005035c62d15c6a126622dc9f5))
* **ai:** replace the in-memory budget with a durable monthly ledger ([#301](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/301)) ([#334](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/334)) ([c4b6afa](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/c4b6afa5549a8480d76694fc5d623240dd778f68))
* **ai:** summarize knowledge hits with citations and audit ids ([#303](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/303)) ([#336](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/336)) ([7864ec7](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/7864ec74957a20c956ed7993b41e75f83af68b14))
* **copilot:** expose assign_task and send_notification agent actions ([#297](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/297)) ([#329](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/329)) ([f643e39](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/f643e39a843d3c6e55c1c919b7375d97107fdd95))
* **engine:** resume AI HITL approval and fail rejected nodes deterministically ([#304](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/304)) ([#337](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/337)) ([64695b6](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/64695b66878ea4e056cd0f61482d13883fec721e))


### Bug Fixes

* **copilot:** require explicit two-step HITL approval confirmation ([#296](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/296)) ([#328](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/328)) ([7003e7f](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/7003e7f0baaeb93f9f778c461a2a044cb3f1ecab))

## [1.4.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.3.0...v1.4.0) (2026-11-15)


### Features

* **ai:** add a multi-provider AI gateway with routing and fallback ([#324](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/324)) ([414933b](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/414933b032945561eb4c6e56f9ca0afd95163947))
* **ai:** add a versioned gRPC/protobuf contract with REST fallback ([#323](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/323)) ([34fe32d](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/34fe32d3c73768a529efa4f6cbef17c65dc41b1a))
* **ai:** add AI response latency metrics and an async Copilot job path ([#322](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/322)) ([58497a8](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/58497a8c3516875f0adde3bc513a77dbf7e9a014))
* **ai:** add golden-set precision/recall evaluation harness ([#279](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/279)) ([#310](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/310)) ([64b6deb](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/64b6debaeedcbd269351a69b6837b2457f9a1421))
* **ai:** add no-answer and low-confidence knowledge guard ([#281](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/281)) ([#313](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/313)) ([6696d27](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/6696d2706c766e859cbb807747ed05ae07e933c3))
* **ai:** add schema-validated EXTRACT action to AI_TASK ([#287](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/287)) ([#319](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/319)) ([d767364](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d767364a24c29bedacfed4521b9cc320599cb38b))
* **ai:** enforce Copilot LLM budget, cache, rate limits and fallback ([#294](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/294)) ([#326](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/326)) ([45a85fe](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/45a85fe2e8e43de729af2f97a884be551a87ea3c))
* **ai:** enforce prompt versioning and record prompt hashes ([#289](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/289)) ([#321](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/321)) ([9c0b794](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/9c0b79420d868a8d6dd84f206035d6498e376c72))
* **analytics:** implement advanced dashboard aggregations ([#285](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/285)) ([#317](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/317)) ([856fc74](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/856fc744f1a77628c8c700308dec1fcc35b6ea5e))
* **copilot:** enforce end-to-end idempotency for duplicate requests ([#283](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/283)) ([#315](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/315)) ([97b5f1c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/97b5f1c69a3d9522f93914f90b20afef6746072a))
* **knowledge:** add embeddings, hybrid retrieval and graded evaluation ([#325](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/325)) ([8d6e278](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/8d6e2788bb879f4f5aa9a7cb749ad802cf36106e))
* **observability:** add OpenSearch log analysis and correlation search ([#286](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/286)) ([#318](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/318)) ([5924bee](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/5924bee1ef39616abaed7fa7eb1d49b6f36bdd8d))
* **task:** bind AI HITL handover to a real APPROVAL task ([#288](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/288)) ([#320](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/320)) ([0ac0222](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0ac02226aa34fdb331cae764b7b6d5856f636431))

## [1.3.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.2.0...v1.3.0) (2026-11-14)


### Features

* **ai:** implement phase 2 copilot and agentic workflow automation ([#277](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/277)) ([9402302](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/9402302c5f03862b9336662029240f8d2fa46d6b))

## [1.2.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.1.1...v1.2.0) (2026-11-13)


### Features

* **designer:** palette drag-and-drop, history and graph validation ([#198](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/198)) ([#260](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/260)) ([3163d07](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3163d070ceebcf67041a1d8567da40430857cf1d))
* **engine:** add generic per-node retry policies with node DLQ ([#210](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/210)) ([#273](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/273)) ([249194c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/249194c9927c887750a55e01b09214e0d95baca3))
* **forms:** link FILE fields to scanned document uploads ([#200](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/200)) ([#262](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/262)) ([0a5eb19](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0a5eb19fd8e19737d547bcb7ed52a5436bc793f6))
* **frontend:** standardize server state on TanStack Query ([#202](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/202)) ([#264](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/264)) ([2c5c05a](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/2c5c05a40b353f7f346cc7666ab8c342255cc7ce))
* **load-test:** prove 1000-tenant isolation, races and SLOs ([#201](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/201)) ([#263](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/263)) ([d88971e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d88971efc57e060f723a6d45461103ac4b1a1116))
* **local-stack:** make the default profile runnable and fully provisioned ([#213](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/213)) ([#276](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/276)) ([0eacd71](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0eacd7139d66cea1d49f897d3b67e83788f712a8))
* **notification:** publish requests from task and workflow events ([#203](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/203)) ([#265](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/265)) ([bc01efb](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/bc01efb60fbb2eaaaa1164403d367ba116831fc4))
* **notification:** real email, SMS and push delivery transports ([#204](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/204)) ([#266](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/266)) ([f21823c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/f21823c96b7bb01df5674d7a4c7e942fc899a80d))
* **notification:** route failures to the notification DLQ with alert and replay ([#205](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/205)) ([#267](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/267)) ([aeed9e9](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/aeed9e9a374f20174e114bce04d6901eaf9899fc))


### Bug Fixes

* **ci:** build images without the Ubuntu archive ([#258](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/258)) ([8e5b408](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/8e5b408a415a8f4b56aead84f9de471834930c92))
* **document:** route document lifecycle events to the document topic ([#208](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/208)) ([#271](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/271)) ([4c381b3](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4c381b3d756ca2a5ea00c064b398f27d31378302))
* **notification:** align retry budget with the specified policy ([#206](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/206)) ([#269](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/269)) ([fd851c3](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/fd851c32e957350dc31281f5e29842d5b7885ade))
* **task:** route escalation events to a dedicated consumer ([#207](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/207)) ([#270](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/270)) ([e90de16](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/e90de16035613dc5ea61f851a01e7f7b74c17c6f))

## [1.1.1](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.1.0...v1.1.1) (2026-11-10)


### Bug Fixes

* **release:** generate SBOMs from the backend POM and add recovery ([#243](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/243)) ([#252](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/252)) ([4c2cc25](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4c2cc25fa7b7bdaf5bd1c569bda12d555b98864b))

## [1.1.0](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.0.4...v1.1.0) (2026-11-10)


### Features

* **ci:** coverage ratchet, changed-line gate and trend ([#196](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/196)) ([#250](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/250)) ([06fce80](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/06fce80a3c3f0b3f8248e7f2e11e3fce2cd3cb71))
* **identity:** propagate correlation IDs end to end ([#245](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/245)) ([9032343](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/90323439a7befe62185dae6dec2845c06b380668))
* **infra:** add a complete one-command local stack ([#241](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/241)) ([74a74df](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/74a74df82da0a5f101c4aaa5363ba74070ad6527))
* **observability:** prove metrics, traces and logs in CI ([#242](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/242)) ([344cc72](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/344cc72870fa79985c8c99c5b7abd22b745038ee))
* **openapi:** enforce controller and breaking-change contracts ([#246](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/246)) ([3c67c63](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3c67c63e709bbf1e607ed839a1b3b8eecc131bc7))
* **organization:** assign roles through positions ([#194](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/194)) ([#248](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/248)) ([ada3d8f](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ada3d8f765d4c6461001b54c1549e069f3f9de5a))
* **organization:** gate coverage and reject duplicates ([#195](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/195)) ([#249](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/249)) ([cd46992](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/cd4699294a62fb2b4d50efe4dbaca419b6f5cc8c))
* **sbom:** generate, merge, sign and gate SBOMs for every layer ([#247](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/247)) ([bc135de](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/bc135de7d1298b8f10b1f445a3df821be9920546))

## [1.0.4](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.0.3...v1.0.4) (2026-11-09)


### Bug Fixes

* **ci:** gate on the shipped SBOM and pin the vulnerable transitives ([#239](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/239)) ([eb56652](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/eb5665242d95513bcd896c8d096410a2a9e796e4))
* **ci:** verify the Argo CD CLI against the release checksum manifest ([#238](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/238)) ([82d35aa](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/82d35aa56f698d957ee2777c8c4f99e5e8fde4e4))

## [1.0.3](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.0.2...v1.0.3) (2026-11-09)


### Bug Fixes

* **k8s:** make the HPA effective with requests, behavior and PDBs ([#235](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/235)) ([13dadff](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/13dadff4edf8dc8e69bbba2571073ec7c7fca12a))
* **security:** deliver secrets from Vault with External Secrets ([#236](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/236)) ([e6cbf75](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/e6cbf75d81d270ecdb74066912b548b3561a70a5))

## [1.0.2](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.0.1...v1.0.2) (2026-11-09)


### Bug Fixes

* **frontend:** harden CSP with per-request nonces ([#230](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/230)) ([07dbdda](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/07dbdda9cb92380f1a87d2095d61e3e7a85ffa52))

## [1.0.1](https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.0.0...v1.0.1) (2026-11-08)


### Bug Fixes

* **release:** align the release PR component with the manifest ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#225](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/225)) ([adec124](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/adec124f301b2f54acc16db72d6cbc95ac9a3593))
* **release:** keep the release PR component empty for the root package ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#226](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/226)) ([aca2406](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/aca2406478487ee077f7bf472e7c8b9b2df8c5bd))

## 1.0.0 (2026-11-08)


### Features

* advanced workflow automation, notifications, documents and analytics ([#113](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/113)) ([9e15528](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/9e155281f0f45ba82963e94eed0f8f7f76282901))
* **ai:** enable the AI node and add a sandboxed SCRIPT node ([#155](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/155)) ([0518e2e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0518e2eb44568160039e9ce3154d0c7cc355439f))
* **analytics:** harden OpenSearch sink with templates, retry and DLQ ([#147](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/147)) ([1c33a90](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/1c33a90015a7eb5af806b8563858e6580cb18b39))
* **cdc:** add Debezium outbox connector and measured cutover plan ([#154](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/154)) ([4fa2862](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4fa2862b63dcd4e41207cf34b78a687f26ce8340))
* close Faz 1 preflight security and reliability gaps ([#82](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/82)) ([ec40c2c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ec40c2c6874216c9186a18eb37ebfe5b7e7ec3e7))
* **contracts:** extend Pact suites, AI message contract and Avro registry compatibility ([#89](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/89)) ([#110](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/110)) ([98ace4c](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/98ace4ca50d89e6da52458898f60eea6801a4784))
* deliver the AWAP core platform services ([#25](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/25)) ([59547cf](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/59547cfe6f3c6dcd0f4b43dd86e2becb77952861))
* **designer:** add edge-level condition editing ([#134](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/134)) ([#168](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/168)) ([3f4e86d](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3f4e86d1796910620fd31fd2f3f4757e86dbebc6))
* **documents:** stream live scan status updates ([#135](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/135)) ([#169](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/169)) ([2993bb9](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/2993bb9be990cfa8a936d9d8694faaffb47e1452))
* **engine:** add deterministic log-driven replay ([#139](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/139)) ([eeb3f9e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/eeb3f9eb39f9b0fcc378c331b75571332054882a))
* **engine:** add saga compensation for sub-process and integrations ([#133](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/133)) ([#166](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/166)) ([1c20c6b](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/1c20c6badf0a5e31d753b8558fb68c0cf7c2a05e))
* **engine:** add workflow pause/resume operations ([#51](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/51)) ([ee1561f](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ee1561f0f0740ee9c88350f779c2e8ccec1114dc))
* **engine:** dual-consume the legacy awap.dlq topic ([#123](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/123)) ([#146](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/146)) ([a1df3d7](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/a1df3d700c24adb3aeaa07b01b771e181d02b083))
* **engine:** enforce measurable node timeouts ([#138](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/138)) ([a5879bf](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/a5879bf2d051733e8937f91bc3998d74bc9c940f))
* **engine:** integrate Kafka Schema Registry with Avro schemas ([#58](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/58)) ([22b6ba8](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/22b6ba80bfa8bc222162ec38ae2aa43b7845e08c))
* **file:** quarantine uploads and promote only after clean scan ([#141](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/141)) ([847faf1](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/847faf13240afded0211476362c3eb5b0f1405ee))
* **frontend:** add shadcn/ui with button component ([8562f49](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/8562f49603bc65c7e1a1e0b8b780f4dfd157b66e))
* **frontend:** add tenant selection and switcher ([#53](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/53)) ([dd5e9c3](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/dd5e9c36b221aa116cca95022064d406cc5635ab))
* **governance:** apply and verify repository labels and milestones ([#180](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/180)) ([#217](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/217)) ([06d3c30](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/06d3c306ba71465fc8f2ae970e6d438b63fc28a9))
* **governance:** enforce main branch protection with drift detection ([#178](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/178)) ([#214](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/214)) ([64a5a7d](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/64a5a7daf6458bd518076cd0462dff9a8a566eb6))
* harden the AWAP platform (RBAC, RLS, ClamAV, workflow engine, Vault, frontend) ([#26](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/26)) ([b598061](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/b5980618b2831317f6ca2a305abf8e21215921b3))
* **identity:** add JPA tenant filter as defense-in-depth ([#55](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/55)) ([4911844](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4911844334ef4d70b4759206593961ee6c4b846f))
* **identity:** add tenant admin invitation flow ([#52](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/52)) ([379bc01](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/379bc010b63bed2c2b9204de240852b34cbde211))
* **identity:** allow SYSTEM_ADMIN cross-tenant limit updates under RLS ([#54](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/54)) ([0f90e98](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0f90e985bf08b91eda5373f2346c73bcb9976666))
* implement parallel/merge gateways, calibrate DLQ alerts, prove Avro schema evolution ([#83](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/83)) ([4b64e18](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4b64e18c1e29e586a4a62e77706677f9ae9f39df))
* **load-test:** cover analytics, documents, notifications and webhooks in k6 ([#152](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/152)) ([4f4b502](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4f4b502101a33faeb124993fa464fd0cb994c94c))
* **modules:** implement notification, analytics, document and AI modules ([#97](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/97)) ([#100](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/100)) ([1a26ffb](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/1a26ffbd77a992833d856b2ba3956b6a36d72da9))
* **notification:** add read/unread state to in-app notifications ([#149](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/149)) ([4d3977d](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/4d3977d3d83b7c955089e3ba68862b0d86375dec))
* **notification:** add TTL and business-key dedupe policy ([#143](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/143)) ([ce278c9](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ce278c9419f3e7f6aec796ba501726ecaffdfd18))
* **notification:** complete tenant template management ([#127](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/127)) ([#165](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/165)) ([f0b9b2e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/f0b9b2ed570b052bf08e736ad90fba47d660bc17))
* **notification:** manage tenant notification templates ([#150](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/150)) ([861a547](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/861a547e748d4e2f56967d890e899e2fa8e5dab2))
* **notification:** move retries into a leased scheduler ([#142](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/142)) ([64af0da](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/64af0da65ad5a35acbad9fae5b943be034b724cd))
* **observability:** add a Trivy regression signal ([#162](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/162)) ([9d3a4f5](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/9d3a4f58adb9b5769135aa657fda999443717125))
* **observability:** add task decision metric and Prometheus/Grafana DoD ([#61](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/61)) ([cfb150e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/cfb150e13bfde07b5cab04789761e4d20b5f4504))
* **observability:** add workflow, notification and outbox panels and alerts ([#153](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/153)) ([f70744a](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/f70744a8e938bc3752b8be38dc4132fe23524fa5))
* **ops:** automate backup/DR, trace verification, secrets gate and compliance inventory ([#98](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/98)) ([#99](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/99)) ([21a1adf](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/21a1adfc1f305368c338a8eeb8ad593491575134))
* **organization:** publish organization change events via outbox ([#57](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/57)) ([0a0a906](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0a0a90631e82f95897f8b8efdb3dc3db5c957288))
* **outbox:** fail fast on the JPA relay fallback and expose the active relay path ([#145](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/145)) ([46d9906](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/46d9906b63175ff4aa28ba06d87d38e72a24940a))
* **outbox:** reconcile rows claimed but never published ([#144](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/144)) ([365ca81](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/365ca817697ed97278f600f4383b82c1e65eca18))
* raise coverage gate, add ADR-003 module skeletons, partition scheduler and SLO alerts ([#84](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/84)) ([3c2cb8f](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3c2cb8fa8928e48f9b7d1197a9532a03e7dbce9c))
* **release:** automate versioning and changelog with release-please ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#215](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/215)) ([0e1433b](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/0e1433b2618a607491161e474fc269cc53edae89))
* scaffold AWAP monorepo (backend, frontend, ai-layer, infra, CI/CD) ([dab1524](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/dab15246a25873bcc3bb4ec507bfe5eb12942226))
* **security:** replace in-memory auth rate limiter with Redis Lua script ([#95](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/95)) ([#102](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/102)) ([21e128e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/21e128eef287584c1a7e923bd80e873d4beeca25))
* **tasks:** persist decision comment on approve/reject ([#50](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/50)) ([49c90c8](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/49c90c8fcbc12f791b9949bf33404dc7f71416ee))
* **usage:** tenant usage metering and quota telemetry ([#148](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/148)) ([ead2f6e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/ead2f6e593bf6937fc4ca2d1f8c83e48d9f7ac43))
* **webhook:** durable retry queue and DLQ pipeline for webhook nodes ([#137](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/137)) ([a9757a1](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/a9757a1232396290e5308599ee14a7e856c2e209))
* **workflow:** pin and validate SUB_PROCESS definition version ([#140](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/140)) ([5bae215](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/5bae2151d9fe255bdb38c260b4a917d5df3453b3))


### Bug Fixes

* **ai-layer:** build the uv image from the python 3.15 base instead of a missing uv tag ([#64](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/64)) ([758a28a](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/758a28aed1c73372e559d729b8b2a8823dac2ce2))
* **ci:** avoid secrets context in conditional expressions for OWASP step ([6ad7c0b](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/6ad7c0b7b5af7ca3119ed52bf480a6ec55d6d2ff))
* **ci:** generate Next.js route types before typecheck and use v-prefixed trivy-action tag ([d8bc5dc](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d8bc5dc46b6e6a67e13a4c776d2891dce8ff2e91))
* **ci:** install modules before OWASP scan to resolve sibling dependency ([d7f7d57](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d7f7d5705d3b244eca72ee9a69d42922d21e12c7))
* **ci:** move OWASP NVD API key guard to step level ([1c8aa7b](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/1c8aa7b76b35a9720d3a2008abf2b6a82ccbe53c))
* **governance:** keep read-only drift checks independent of merge settings ([#180](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/180)) ([#219](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/219)) ([3412984](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/3412984ec3a98ae3f304fb1fc2322a8f28c115e0))
* **load-test:** stop failing the nightly k6 run on unauthenticated requests ([#177](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/177)) ([304db38](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/304db3800e2cba729bfa0e7945ab439f3e85f5cf))
* **release:** detect app credentials outside the workflow if expression ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#221](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/221)) ([d7fd64e](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/d7fd64ed9ce9b557e0e331ba874a382276f8fbaf))
* **release:** support a GitHub App token for release automation ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#220](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/220)) ([8c9a5c6](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/8c9a5c6e46a9016aa7650c132676f8d24ebce77c))
* **release:** trust the app mint step instead of repo push permissions ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#223](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/223)) ([a066449](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/a06644992b6924c238cd11a1690b084cc380cb3b))
* **release:** verify GitHub App installation permissions in the preflight ([#179](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/179)) ([#222](https://github.com/koraysrn/ai-native-workflow-automation-platform/issues/222)) ([446abd0](https://github.com/koraysrn/ai-native-workflow-automation-platform/commit/446abd029f9afb5fef75c3e21728859af4ab4934))

## [Unreleased]

### Added

- Monorepo scaffold (backend, frontend, ai-layer, infra)
- Pilot version compatibility verification (see `COMPATIBILITY.md`)
- Repository governance (CODEOWNERS, PR template, commitlint, Renovate, Dependabot)
- CI/CD foundations (see `.github/workflows`)
- Advanced workflow nodes: DECISION, CONDITION, WEBHOOK, SUB_PROCESS and explicit
  PARALLEL_GATEWAY/MERGE_GATEWAY aliases, with node-level timeout and retry.
- Deterministic replay/recovery with external-call suppression and a recovery endpoint.
- Notification delivery ledger (idempotent consumer), localized templates, web channel,
  exponential backoff and per-topic dead-letter queues.
- Document API with presigned MinIO uploads/downloads, version history and tenant-scoped access.
- Analytics aggregates in PostgreSQL, an optional OpenSearch raw-event sink and a dashboard API.
- Dedicated outbox relay connection pool, configurable batch size and SECURITY DEFINER relay
  functions so the relay works under row-level security.
- Kafka consumer tenant context so notification/analytics/document writes satisfy RLS.
- Frontend designer support for the new node types plus Analytics and Documents screens.
- OpenAPI contract entries for the new document, notification, analytics and recovery endpoints.
- Live document scan status over tenant-scoped SSE, with a reconnect/polling hook, in-place row
  updates, PROMOTED-only download gating and INFECTED/accessibility announcements.
- Saga compensation for SUB_PROCESS and external integrations: durable `saga_instances`/
  `saga_steps`, reverse-order compensation, per-step retries/timeouts, DLQ, crash recovery,
  manual intervention API, audit rows and metrics.
- Live-stack Playwright journey covering the seeded tenant, dashboard, workflow start, task
  decision, document scan projection and analytics aggregates, with CORS headers for
  `X-Tenant-Id`/`X-XSRF-TOKEN`, an SPA-compatible CSRF bootstrap endpoint/handler, an opt-out for
  runtime bucket provisioning, and distinct Kafka consumer groups for the analytics/usage
  listeners that share a topic.
- Workflow start now advances the managed entity returned by `save()`, so the persisted instance
  reaches `COMPLETED` instead of remaining `CREATED` while the API response reported the advanced
  state.
- Measured polling-vs-CDC outbox benchmark from the Compose stack: published-lag samples, p50/p95/max,
  the `evaluateCutover()` verdict, a committed baseline and CI artifacts. The CDC deployment now uses
  `wal_level=logical`, partition-aware topic filtering, `REPLICA IDENTITY FULL` (V50) and the
  Debezium image's environment contract.
- Trivy regression signal for the dependency gate: a CVE severity breakdown and annotations in the
  CI job summary, a retained JSON artifact, and a tracking issue after two consecutive failing
  `main` runs. The CI-only decision is recorded in ADR-0005 and the triage procedure in runbook O21.
- Enforced branch protection for `main`: an idempotent apply/verify/dry-run script with the required
  check names defined once and validated against the actual CI jobs, a scheduled drift workflow with
  a dedicated admin token, and an explicit audited single-maintainer break-glass procedure (runbook
  O22). Every script mode and error path is exercised in CI.
