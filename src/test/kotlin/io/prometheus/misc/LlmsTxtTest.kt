/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

// llms.txt is what an LLM reads first about the project, from the repository or from the docs site, whose llms.txt
// make build-site writes from it, with a link to each page's Markdown after it (scripts/llms_export.py). Its links to
// the site reach a page the site has, and the section they name, and it holds no snippet marker, which only the site's
// pages have resolved.
class LlmsTxtTest : StringSpec() {
  private val llms by lazy { File(LLMS_TXT).readText() }

  init {
    "every link in llms.txt to the docs site should reach a page it has, and the section it names" {
      val links =
        WebsitePages.SITE_LINK
          .findAll(llms)
          .filterNot { it.groupValues[1].substringBefore('/') in NOT_PAGES }
          .toList()
      links.shouldNotBeEmpty()

      links.filterNot { WebsitePages.reaches(it) }.map { it.value }.shouldBeEmpty()
    }

    "llms.txt should hold no snippet marker, which the site's llms.txt would carry unresolved" {
      llms shouldNotContain SNIPPET_MARKER
    }

    "make build-site should write the site's llms.txt and each page's Markdown after the site" {
      val recipe =
        File(MAKEFILE)
          .readText()
          .substringAfter("\nbuild-site:")
          .substringBefore("\n\n")
      recipe shouldContain "zensical build"
      recipe.substringAfter("zensical build") shouldContain EXPORT_SCRIPT
    }
  }

  companion object {
    private const val LLMS_TXT = "llms.txt"
    private const val MAKEFILE = "Makefile"
    private const val EXPORT_SCRIPT = "scripts/llms_export.py"
    private const val SNIPPET_MARKER = "--8<--"

    // What the site serves that no page of its docs is: the KDocs, and the files the export script writes.
    private val NOT_PAGES: Set<String> = ["kdocs", "llms", "llms-full"]
  }
}
