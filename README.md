# NENIFIX JARVIS — Android

Native Android personal AI assistant foundation, developed by **NENIFIX Brand Engineering**.

## Current status

This first milestone is the branded Kotlin + Jetpack Compose app shell and automated Debug APK build. AI chat, persistent memory, voice, MCP tools and expanded phone control are roadmap features, not yet implemented.

## Build

Requires JDK 17 and Gradle 8.13. Run `gradle assembleDebug`. APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Security

Never commit API keys or personal data. Sensitive Android capabilities must be opt-in, permission-gated and explained. Consequential actions require confirmation.

## Roadmap

1. App shell and CI build.
2. OpenAI-compatible provider settings and chat.
3. Conversation history and long-term memory controls.
4. Speech recognition and text-to-speech.
5. MCP client, tool discovery and permission broker.
6. Native phone actions and optional accessibility harness.
7. Wake-word experiment and release signing.

Developer: **NENIFIX Brand Engineering** — Engineering Brands. Building the Future.

See [phone harness research](docs/PHONE-HARNESS-RESEARCH.md).