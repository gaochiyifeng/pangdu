# Markdown rendering components

The Android chat UI uses the unmodified Maven artifact `io.noties.markwon:core:4.6.2`, by Dimitry Ivanov (noties), licensed under Apache License 2.0. Its license is packaged in `Markwon-4.6.2-LICENSE.txt`.

- Source/release: https://github.com/noties/Markwon/tree/v4.6.2
- License: https://github.com/noties/Markwon/blob/v4.6.2/LICENSE
- Dependency definition: https://github.com/noties/Markwon/blob/v4.6.2/markwon-core/build.gradle

Markwon core includes `com.atlassian.commonmark:commonmark:0.13.0`, Copyright (c) 2015–2016 Atlassian Pty Ltd, under the BSD 2-Clause license. Its complete license is packaged in `commonmark-java-0.13.0-LICENSE.txt`.

- Source/license: https://github.com/atlassian/commonmark-java/blob/commonmark-parent-0.13.0/LICENSE.txt

Only the core renderer is included. HTML rendering, network image loaders, syntax-highlighting engines, and WebView components are not enabled. The app's custom configuration renders HTML nodes as literal text, keeps image captions without loading their destinations, and opens only explicit user-clicked HTTP(S) links.
