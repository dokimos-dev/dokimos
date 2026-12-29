"""Builds the quickstart project from the page and checks that it behaves as described.

It also compiles the homepage samples and the test from the MCP page, and tries the BOM from the installation page. Install the Dokimos modules in the local Maven repository first,
then run this with the version to test:

    python3 docs/scripts/check_samples.py 0.36.0-SNAPSHOT maven
"""

import http.server
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import threading

DOCS = pathlib.Path(__file__).resolve().parents[1]
PAGE = (DOCS / "docs/getting-started/quickstart.md").read_text()
INSTALLATION = (DOCS / "docs/getting-started/installation.md").read_text()
MCP_PAGE = (DOCS / "docs/integrations/evaluate-mcp-servers.md").read_text()
HOMEPAGE = (DOCS / "src/pages/index.tsx").read_text()

# What the homepage samples leave out.
HOMEPAGE_IMPORTS = """import static dev.dokimos.core.Assertions.assertEval;
import static dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS;
import dev.dokimos.core.*;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.springai.SpringAiSupport;
import org.springframework.ai.chat.client.ChatClient;
import java.util.*;
import org.junit.jupiter.api.Test;
"""
HOMEPAGE_STUBS = """interface Assistant { String answer(String question); }
interface Llm { String generate(String prompt); }
"""


class FakeModel(http.server.BaseHTTPRequestHandler):
    """Answers like the OpenAI API: calls the tool if there is one, and rates every answer 1.0."""

    protocol_version = "HTTP/1.1"

    def do_POST(self):
        request = json.loads(self.read_body())
        last = request["messages"][-1]
        message = {"role": "assistant", "content": '{"score": 1.0, "reason": "ok"}'}
        tools = json.dumps(request.get("tools"))
        # Without the -parameters option, the argument would be called arg0.
        if "orderNumber" in tools and last["role"] == "user" and "1001" in last["content"]:
            call = {"name": "orderStatus", "arguments": json.dumps({"orderNumber": "1001"})}
            message = {
                "role": "assistant",
                "content": None,
                "tool_calls": [{"id": "call-1", "type": "function", "function": call}],
            }
        elif last["role"] == "tool":
            message["content"] = last["content"]
        response = {
            "id": "1",
            "object": "chat.completion",
            "created": 1,
            "model": request["model"],
            "choices": [{"index": 0, "message": message, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
        }
        body = json.dumps(response).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_body(self):
        if "Content-Length" in self.headers:
            return self.rfile.read(int(self.headers["Content-Length"]))
        body = b""
        while size := int(self.rfile.readline(), 16):
            body += self.rfile.read(size)
            self.rfile.readline()
        self.rfile.readline()
        return body

    def log_message(self, *args):
        pass


def blocks(title, page=PAGE):
    found = re.findall(r"```\w+ title=\"" + re.escape(title) + r"\"\n(.*?)\n```", page, re.S)
    if not found:
        sys.exit(f"The page has no code block with the title {title}")
    return found


class Project:
    def __init__(self, folder, version, tool, model_url):
        self.folder = folder
        self.version = version
        self.tool = tool
        self.model_url = model_url

    def write(self, path, text):
        text = re.sub(r"\$\{dokimos\.?[vV]ersion\}", self.version, text)
        text = text.replace("OpenAiApi.builder()", f'OpenAiApi.builder().baseUrl("{self.model_url}")')
        file = self.folder / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def copy(self, path):
        self.write(path, blocks(path)[0])

    def replace(self, path, old, new):
        text = (self.folder / path).read_text()
        if old not in text:
            sys.exit(f"{path} does not contain: {old}")
        self.write(path, text.replace(old, new, 1))

    def add_dependencies(self, build, dependencies):
        if self.tool == "maven":
            self.replace(build, "    </dependencies>", dependencies + "\n    </dependencies>")
        else:
            self.replace(build, "dependencies {\n", "dependencies {\n" + dependencies + "\n")

    def test(self, name, expected=None, api_key=None):
        """Runs the tests. They must pass, or fail with the expected output."""
        env = {k: v for k, v in os.environ.items() if k not in ("CI", "GITHUB_ACTIONS", "OPENAI_API_KEY")}
        if api_key:
            env["OPENAI_API_KEY"] = api_key
        command = ["mvn", "-B", "test"] if self.tool == "maven" else [os.environ.get("GRADLE", "gradle"), "test", "--rerun"]
        run = subprocess.run(command, cwd=self.folder, env=env, capture_output=True, text=True, timeout=600)
        output = run.stdout + run.stderr
        problems = []
        if (run.returncode == 0) != (expected is None):
            problems.append(f"exit code {run.returncode}")
        # Gradle indents the output, so compare without the leading spaces.
        printed = {line.strip() for line in output.splitlines()}
        for line in (expected or "").splitlines():
            if not any(line.strip() in p for p in printed):
                problems.append(f"missing in the output: {line.strip()}")
        if problems:
            print(output)
            sys.exit(f"FAILED {name}: " + "; ".join(problems))
        print(f"ok: {name}", flush=True)


def use_bom(project, build):
    """Takes the version from the BOM, as the installation page shows, instead of repeating it."""
    snippet = next(b for b in re.findall(r"```(?:xml|groovy)\n(.*?)\n```", INSTALLATION, re.S)
                   if "dokimos-bom" in b and (build == "pom.xml") == b.startswith("<"))
    text = (project.folder / build).read_text()
    if build == "pom.xml":
        text, count = re.subn(r"(<artifactId>dokimos-[\w-]+</artifactId>)\s*<version>[^<]*</version>", r"\1", text)
        text = text.replace("    <dependencies>", snippet + "\n    <dependencies>", 1)
    else:
        text, count = re.subn(r"testImplementation \"dev\.dokimos:dokimos-[\w-]+:[^\"]*\"", "", text)
        text = text.replace("dependencies {\n", "dependencies {\n" + snippet + "\n", 1)
    if count != 2:
        sys.exit(f"Expected two Dokimos dependencies in {build}, found {count}")
    project.write(build, text)


def main(version, tool):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeModel)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    router = "src/main/java/TicketRouter.java"
    broken = " " * 8 + blocks("TicketRouter.java, broken on purpose")[0]
    good = next(line for line in blocks(router)[0].splitlines() if "delivery" in line)

    with tempfile.TemporaryDirectory() as folder:
        project = Project(pathlib.Path(folder), version, tool, f"http://127.0.0.1:{server.server_port}")
        build = "pom.xml" if tool == "maven" else "build.gradle"
        project.copy(build)
        if tool == "gradle":
            local = "mavenLocal { content { includeGroup 'dev.dokimos' } }"
            project.replace(build, "mavenCentral()", local + "\n    mavenCentral()")
        project.copy(router)
        project.copy("src/test/java/TicketRouterTest.java")
        project.test("step 1 passes")

        outputs = blocks("Output")
        project.replace(router, good, broken)
        project.test("step 2 fails", outputs[0])
        project.replace(router, broken, good)

        project.copy("src/test/java/TicketRouterGateTest.java")
        project.test("step 3 writes the baseline")
        path = re.search(r"writes `(src/test/resources/\S+?\.json)`", PAGE).group(1)
        if not (project.folder / path).exists():
            sys.exit(f"The page says that the first run writes {path}, but it does not")
        project.replace(router, good, broken)
        project.test("step 3 fails", outputs[1])
        project.replace(router, broken, good)

        project.add_dependencies(build, blocks(f"{build} (dependencies)")[0])
        agent = "src/main/java/SupportAgent.java"
        project.copy(agent)
        project.copy("src/test/java/SupportAgentTest.java")
        project.test("step 4 writes the baseline", api_key="fake")
        project.replace(agent, ".defaultTools(new OrderTools())", "")
        project.test("step 4 fails", outputs[2], api_key="fake")
        project.replace(agent, "you talk about them.\")\n", "you talk about them.\")\n.defaultTools(new OrderTools())")

        samples = dict(re.findall(r"const (\w+) = `(.*?)`;", HOMEPAGE, re.S))
        fields = "  Assistant assistant = q -> q;\n  Llm llm = p -> p;\n"
        hero = samples["HERO_CODE"].replace("{\n", "{\n  ChatClient agent;\n", 1)
        first = samples["FIRST_EVAL_CODE"].replace("{\n", "{\n" + fields, 1)
        # Compiled only: the names do not match what the build tools run as tests.
        project.write("src/test/java/Hero.java", HOMEPAGE_IMPORTS + hero.replace("RefundTest", "Hero").replace("@Test", ""))
        project.write("src/test/java/First.java", samples["FIRST_EVAL_IMPORTS"] + HOMEPAGE_STUBS + first.replace("FirstEvalTest", "First").replace("@ParameterizedTest", ""))
        project.test("the homepage samples compile")

        before = (project.folder / build).read_text()
        project.add_dependencies(build, blocks(build, MCP_PAGE)[0])
        mcp = blocks("src/test/java/McpServerTest.java", MCP_PAGE)[0]
        # Without @Test, because the server does not exist and Gradle would run every test it finds.
        project.write("src/test/java/McpSample.java", mcp.replace("McpServerTest", "McpSample").replace("    @Test\n", ""))
        project.test("the MCP test compiles", api_key="fake")
        project.write(build, before)
        (project.folder / "src/test/java/McpSample.java").unlink()

        use_bom(project, build)
        project.test("the tests pass with the BOM", api_key="fake")


if __name__ == "__main__":
    main(*sys.argv[1:])
