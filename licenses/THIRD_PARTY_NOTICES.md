# Third-Party Notices

`chick-pkg` itself is distributed together with exactly two bundled runtime libraries in `tools/chick-pkg/lib/`. Both are pinned to exact versions and are verified by SHA-256 in `verifyDistZip`. Neither adds transitive runtime JARs.

| JAR | Maven coordinates | License |
| --- | --- | --- |
| `gson-2.15.0.jar` | `com.google.code.gson:gson:2.15.0` | Apache License 2.0 |
| `tomlj-2.2.0.jar` | `org.tomlj:tomlj:2.2.0` | Apache License 2.0 (bundles the ANTLR 4 runtime under BSD-3-Clause) |

---

## 1. Gson — `gson-2.15.0.jar`

- Project: <https://github.com/google/gson>
- Coordinates: `com.google.code.gson:gson:2.15.0`
- License: Apache License, Version 2.0 — <https://www.apache.org/licenses/LICENSE-2.0>
- Copyright 2008 Google Inc.
- The compile-only `com.google.errorprone:error_prone_annotations` dependency is excluded from the build and is not shipped.

```text
Copyright 2008 Google Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

---

## 2. TomlJ — `tomlj-2.2.0.jar`

- Project: <https://github.com/tomlj/tomlj>
- Coordinates: `org.tomlj:tomlj:2.2.0`
- License: Apache License, Version 2.0 — <https://www.apache.org/licenses/LICENSE-2.0>
- Copyright the TomlJ contributors.

```text
Copyright the TomlJ contributors.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

### 2.1 Bundled ANTLR 4 runtime (shaded inside `tomlj-2.2.0.jar`)

`tomlj-2.2.0.jar` shades the ANTLR 4 runtime under the package `org.tomlj.internal.antlr.v4.runtime.*`. That code is licensed under the BSD-3-Clause License:

```text
Copyright (c) 2012-2022 The ANTLR Project. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
   notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
   notice, this list of conditions and the following disclaimer in the
   documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its
   contributors may be used to endorse or promote products derived
   from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```
