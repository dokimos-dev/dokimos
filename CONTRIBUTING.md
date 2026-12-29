# Contributing to Dokimos

Thanks for your interest in contributing to Dokimos! This guide will help you get started with development, testing, and
submitting your contributions.

## Before You Start

- **Pick an issue.** The ones marked [good first issue](https://github.com/dokimos-dev/dokimos/labels/good%20first%20issue) say where to start and how to run the tests. Issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome) can be larger.
- **Comment on it before you write code.** A maintainer will assign it to you when they can, so that two people do not work on the same thing. If you do not want to continue, say so in the issue. If there is no news for two weeks, someone else can take it.
- **Ask first for larger ideas.** Open an issue or a discussion before you build a new feature or module.
- **One topic per pull request.** For code changes, add a test that fails without your change, and run `mvn spotless:apply` before you push, because CI checks the formatting.
- **AI tools are fine.** You are responsible for the result: read the change, test it, and be ready to explain it in the review.

Until your first pull request is merged, a maintainer must approve each CI run, so it may not start at once.

Please follow our [Code of Conduct](./CODE_OF_CONDUCT.md).

## Prerequisites

- **JDK 17 or higher** installed (the project supports Java 17, 21, and 25)
- **Maven 3.6+** (the project uses it for builds)

Recommended:

- An IDE like IntelliJ IDEA or VS Code with Java support

## Getting Started

1. Clone the repo:

    ```bash
    git clone https://github.com/dokimos-dev/dokimos.git
    ```

2. Build all modules from the root of the repo:

    ```bash
    mvn clean install
    ```

This compiles the code, runs tests, and installs artifacts to your local Maven repository. The build includes:

- **dokimos-core**: Core evaluation framework
- **dokimos-junit**: JUnit integration
- **dokimos-langchain4j**: [LangChain4j](https://docs.langchain4j.dev/) integration
- **dokimos-spring-ai**: [Spring-AI](https://spring.io/projects/spring-ai) integration
- **dokimos-spring-ai-agent**: [Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent) integration
- **dokimos-spring-ai-alibaba**: [Spring AI Alibaba](https://github.com/alibaba/spring-ai-alibaba) graph-agent integration
- **dokimos-adk-java**: [Google ADK for Java](https://google.github.io/adk-docs/) integration
- **dokimos-adk-kotlin**: [Google ADK for Kotlin](https://google.github.io/adk-docs/) integration
- **dokimos-koog**: [Koog](https://docs.koog.ai/) integration
- **dokimos-embabel**: [Embabel](https://github.com/embabel/embabel-agent) agent integration (Java 21+)
- **dokimos-mcp-client**: Evaluation of [MCP](https://modelcontextprotocol.io) servers and their tools
- **dokimos-kotlin**: Kotlin DSL for creating experiments
- **dokimos-examples**: Example implementations for all frameworks
- **dokimos-server-client**: Java client library for the experiment server
- **dokimos-langfuse**: Reporter that sends experiments to [Langfuse](https://langfuse.com)
- **dokimos-server**: Experiment server (backend + frontend)

- To skip tests during build:

```bash
mvn clean install -DskipTests
```

## Project Structure

```
dokimos/
├── dokimos-core/           # Core evaluation framework
├── dokimos-junit/          # JUnit integration
├── dokimos-langchain4j/    # LangChain4j integration
├── dokimos-spring-ai/      # Spring AI integration
├── dokimos-spring-ai-agent/ # Spring AI Agent integration
├── dokimos-spring-ai-alibaba/ # Spring AI Alibaba graph-agent integration
├── dokimos-adk-java/       # Google ADK for Java integration
├── dokimos-adk-kotlin/     # Google ADK for Kotlin integration
├── dokimos-koog/           # Koog integration
├── dokimos-embabel/        # Embabel agent integration (Java 21+)
├── dokimos-mcp-client/     # Evaluation of MCP servers and their tools
├── dokimos-kotlin/         # Kotlin DSL for creating experiments
├── dokimos-server-client/  # Java client library for the experiment server
├── dokimos-langfuse/       # Reporter for Langfuse
├── dokimos-server/         # Experiment server (backend + frontend)
├── dokimos-examples/       # Runnable examples
└── docs/                   # Documentation site (Docusaurus)
```

## Running Tests

### Unit Tests

There are several ways to run the tests, e.g. in IntelliJ you can use the Run widget or the structured tool window.
If you want to run them via your Terminal, use the following command to run all unit tests:

```bash
mvn test
```

To run tests for a specific module, e.g. `dokimos-core`:

```bash
mvn test -pl dokimos-core -am
```

Run a specific test class:

```bash
mvn test -pl dokimos-core -Dtest=ExactMatchEvaluatorTest -am
```

### Integration Tests

Integration tests are marked with `@Tag("integration")` and excluded from regular builds. They typically require
external API keys, such as from OpenAI.

Run integration tests:

```bash
mvn verify -Dgroups=integration
```

Some integration tests need an OpenAI API key:

```bash
export OPENAI_API_KEY='your-api-key-here'
mvn verify -Dgroups=integration
```

### Testing Strategy

- Unit tests use JUnit and AssertJ for assertions
- Tag expensive tests requiring external APIs with `@Tag("integration")`

## Some General Coding Guidelines

- **Java version**: Write code compatible with Java 17, which is the minimum supported version
- **Javadoc**: Public APIs should have Javadoc comments explaining purpose, parameters, return values, and exceptions

## Working on Documentation

The docs site uses Docusaurus. To preview changes:

```bash
cd docs
npm install
npm start
```

This starts a local server at `http://localhost:3000`.

## Running the Experiment Server

To run the experiment server locally for development or testing:

```bash
cd dokimos-server
docker compose up
```

This starts the server at `http://localhost:8080` with a PostgreSQL database.

For configuration options and deployment details, see the [dokimos-server README](./dokimos-server/README.md).

> **Note**: A devcontainer configuration is planned to simplify container-based development workflows.

## Getting Help

- **Questions**: Open a GitHub Discussion
- **Bugs**: Create an issue with reproduction steps
- **Feature requests**: Open an issue describing the use case
