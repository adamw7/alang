---
display_name: ALang
description: Write, test and serve ALang tools in a Docker workspace
icon: /icon/code.svg
tags: [docker, alang, mcp]
---

# ALang on Coder

A [Coder](https://coder.com) template: a Docker workspace with ALang ready to use.

- `alang` on PATH, the latest release or the one you choose when creating the workspace
- VS Code in the browser with the [ALang extension](https://github.com/adamw7/alang/tree/main/editors/vscode)
- `~/alang-project`, a starter tool with a test (`bill.al`), the guide for coding agents (`AGENTS.md`) and an
  `.mcp.json` that serves the tool to MCP clients; or a clone of your own repository
- git and a C compiler (for `alang build`)

The home directory is kept when the workspace stops; everything else is rebuilt.

## Use it

You need a Coder deployment whose provisioner can reach a Docker daemon. From a clone of the repository:

```sh
coder templates push alang -d coder
coder create my-alang --template alang
coder ssh my-alang
```

Then, in the workspace:

```sh
alang test bill.al
alang run bill.al
alang call bill.al split_bill '{"total_cents": 1000, "people": 3}'
```

In code-server, answer *Yes, I trust the authors* when it opens the project: the extension is off until then.

Next: [Your first program](https://github.com/adamw7/alang#your-first-program), and the examples in
`~/.alang/examples`.

## Settings

| Setting | Where | Default |
|---------|-------|---------|
| `alang_version` | asked per workspace | empty: the latest release, updated at each start |
| `git_repo` | asked when creating the workspace | empty: the starter project |
| `image` | template variable | `codercom/example-base:ubuntu` |
| `docker_socket` | template variable | empty: the provisioner's default |
| `cpus`, `memory_mb` | template variables | 0: no limit |

Set a template variable with `coder templates push alang -d coder --variable image=...`. Another image needs glibc
2.35+, curl, git, python3 and a user `coder` with its home in `/home/coder`.

A private `git_repo` needs credentials the workspace has at its first start: Coder's
[external authentication](https://coder.com/docs/admin/external-auth) for `https://`, or your Coder SSH key
(`coder publickey`), added at the git host, for `git@`.

The workspace downloads from `github.com`, `raw.githubusercontent.com`, `codeload.github.com` and `code-server.dev`.
In desktop VS Code, install the extension from the `.vsix` in `~/.cache/alang`.

## Test it

[test.sh](test.sh) starts a Coder server, pushes the template, and creates, uses, restarts and deletes a workspace,
and another that clones a repository. It needs `coder` and Docker, and a user other than root; `KEEP=1` leaves them
running at <http://127.0.0.1:7080>. CI runs it on every push.
