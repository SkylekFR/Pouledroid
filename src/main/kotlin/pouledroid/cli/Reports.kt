package pouledroid.cli

import pouledroid.journeys.PlanReport
import java.nio.file.Path
import kotlin.io.path.writeText

/** A test plan's result for the terminal: one line per journey, then the details of failures. */
fun consoleReport(report: PlanReport): String {
    val lines = report.results.map { r ->
        val status = if (r.ok) "PASS" else if (r.failedStep != null) "FAIL" else "ERROR"
        "$status ${r.journey.padEnd(30)} ${"%6.1f".format(r.seconds)}s  ${r.serial}"
    }.toMutableList()
    lines += "${report.results.count { it.ok }}/${report.results.size} passed in ${"%.1f".format(report.seconds)}s on ${report.devices} device(s)"
    lines += report.results.filter { !it.ok }.map { "\n" + it.details }
    return lines.joinToString("\n")
}

private fun escapeXml(text: String) =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** The JUnit XML format that CI systems (GitHub Actions, GitLab, Jenkins...) display. */
fun junitReport(report: PlanReport): String {
    val cases = report.results.joinToString("\n") { r ->
        val failure = if (r.ok) "" else "<failure message=\"${escapeXml(r.error.take(500))}\">${escapeXml(r.details)}</failure>"
        """  <testcase classname="pouledroid.journeys" name="${escapeXml(r.journey)}" time="${r.seconds}">$failure</testcase>"""
    }
    val failures = report.results.count { !it.ok }
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
        "<testsuite name=\"pouledroid\" tests=\"${report.results.size}\" failures=\"$failures\" time=\"${report.seconds}\">\n" +
        "$cases\n</testsuite>\n"
}

fun writeJunit(path: Path, report: PlanReport) = path.writeText(junitReport(report))
