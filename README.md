# CNKD Identity Reporter

This repository contains the Java source for the CNKD NEXT identity reporter. The plugin has separate modern and legacy adapters because those host APIs have different binary dependencies. The public CNKD NEXT 2.3.2 release bundles the modern V1 plugin.

| Item | Value |
| --- | --- |
| Plugin ID | identity.reporter |
| Source version | 1.1.0 |
| Public bundle target | CNKD NEXT 1.1.24, modern API |
| Bytecode | Java 11 |
| Engine API model | Trusted V1 plugin; depends on host internals |

## Current source and upgrades

The maintenance branch includes durable upload staging, item-level reconciliation and quieter outage reporting. The published 2.3.2 host bundle predates those fixes. This repository still implements the external v1 reporter. For a host that includes `:Eirs-Core`, choose one owner for collection and enforcement. Use `external` to retain this plugin or test `observe` before switching to `builtin`.

See the [upgrade and recovery guide](DELIVERY-CN.md) for backup, replay, compatibility and rollback instructions. See the [legacy adapter guide](identity-reporter/LEGACY-GUIDE-CN.md) for engine-specific limitations.

## Privacy and configuration

The plugin can collect stable connection identity, player name, IP/country observations and match results. A fresh instance may use the configured CNKD EIRS endpoint with automatic registration enabled. Set uploadEnabled=false to retain local records without uploading. Set autoRegister=false to opt out of first-run registration. The reporter and ban synchronization have separate switches.

Configuration and generated identity files are private instance data under data/plugins/data/identity.reporter/. Never commit those files, server tokens, player records, or a production identity. Operators should disclose collection to players and follow applicable privacy requirements.

## Build

Use JDK 17. Obtain Server-All.jar from the matching CNKD NEXT release and place it at libs/Server-All.jar. To build the legacy adapter, provide a compatible older engine as libs/Server-All-legacy.jar. These engine binaries are build inputs and stay out of this source repository.

~~~~powershell
Copy-Item "C:\path\to\Server-All.jar" .\libs\Server-All.jar
.\gradlew.bat :identity-reporter:modernJar
.\gradlew.bat :identity-reporter:legacyJar
~~~~

The source tree preserves both adapters. A legacy JAR must be compiled against the exact legacy API family it targets. Do not treat one engine binary as a substitute for the other.

## Tests

The plugin tests are standalone Java entry points. Build the adapters first, then run:

~~~~powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot'
.\scripts\run-plugin-tests.ps1 -Plugin identity-reporter
~~~~

The runner uses JAVA_HOME when set or the JDK on PATH. Legacy-only checks are skipped when no legacy engine binary is present.

## Distribution

Release assets are built from a tagged source revision and published separately. Each release records adapter type, target host/API, source commit, build time and SHA-256. The artifact already bundled with CNKD NEXT 2.3.2 is a historical 1.1.0 build. A new rebuild can differ byte-for-byte even with the same plugin version, so compare the JAR hash and manifest before replacing a bundled or deployed plugin.

A source commit does not replace a deployed JAR or its approval record.
