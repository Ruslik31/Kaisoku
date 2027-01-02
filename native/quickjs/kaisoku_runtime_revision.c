/* SPDX-License-Identifier: Apache-2.0 */

/* Exported so release packaging can identify the source-built runtime after stripping. */
__attribute__((used, visibility("default")))
const char kaisoku_quickjs_runtime_revision[] = "kaisoku-quickjs-jni-lifetime-v1";
