terraform {
  required_providers {
    coder = {
      source  = "coder/coder"
      version = ">= 2.5"
    }
    docker = {
      source = "kreuzwerker/docker"
    }
  }
}

variable "docker_socket" {
  type        = string
  description = "(Optional) Docker socket URI. Empty: the provisioner's default."
  default     = ""
}

variable "image" {
  type        = string
  description = "The workspace image: glibc 2.35+, with curl, git, python3 and a C compiler, and a user `coder`."
  default     = "codercom/example-base:ubuntu"
}

provider "docker" {
  host = var.docker_socket != "" ? var.docker_socket : null
}

data "coder_provisioner" "me" {}
data "coder_workspace" "me" {}
data "coder_workspace_owner" "me" {}

data "coder_parameter" "alang_version" {
  name         = "alang_version"
  display_name = "ALang version"
  description  = "A [release](https://github.com/adamw7/alang/releases) such as `0.9.0`. Empty: the latest, updated at each start."
  type         = "string"
  default      = ""
  mutable      = true
  validation {
    regex = "^([0-9]+\\.[0-9]+\\.[0-9]+)?$"
    error = "A release such as 0.9.0, or empty for the latest."
  }
}

locals {
  project  = "/home/coder/alang-project"
  git_name = coalesce(data.coder_workspace_owner.me.full_name, data.coder_workspace_owner.me.name)
  labels = {
    "coder.owner"        = data.coder_workspace_owner.me.name
    "coder.owner_id"     = data.coder_workspace_owner.me.id
    "coder.workspace_id" = data.coder_workspace.me.id
  }
}

resource "coder_agent" "main" {
  arch           = data.coder_provisioner.me.arch
  os             = "linux"
  dir            = local.project
  startup_script = file("${path.module}/startup.sh")

  env = {
    # The agent expands $PATH. Set here so that every terminal, code-server and the VS Code extension find `alang`.
    PATH                = "/home/coder/.local/bin:$PATH"
    ALANG_VERSION       = data.coder_parameter.alang_version.value
    ALANG_PROJECT       = local.project
    GIT_AUTHOR_NAME     = local.git_name
    GIT_AUTHOR_EMAIL    = data.coder_workspace_owner.me.email
    GIT_COMMITTER_NAME  = local.git_name
    GIT_COMMITTER_EMAIL = data.coder_workspace_owner.me.email
  }

  metadata {
    display_name = "ALang"
    key          = "alang"
    script       = "alang version"
    interval     = 60
    timeout      = 5
  }

  metadata {
    display_name = "CPU Usage"
    key          = "cpu"
    script       = "coder stat cpu"
    interval     = 10
    timeout      = 1
  }

  metadata {
    display_name = "RAM Usage"
    key          = "ram"
    script       = "coder stat mem"
    interval     = 10
    timeout      = 1
  }
}

# VS Code in the browser. startup.sh installs the ALang extension into it.
module "code-server" {
  count    = data.coder_workspace.me.start_count
  source   = "registry.coder.com/coder/code-server/coder"
  version  = "~> 1.0"
  agent_id = coder_agent.main.id
  folder   = local.project

  # The extension runs only in a trusted folder: ask on opening one, instead of leaving it off in Restricted Mode.
  settings = {
    "security.workspace.trust.startupPrompt" = "always"
  }
}

resource "docker_volume" "home" {
  name = "coder-${data.coder_workspace.me.id}-home"

  # Never replace the volume, and with it the user's files, because an attribute changed.
  lifecycle {
    ignore_changes = all
  }

  dynamic "labels" {
    for_each = local.labels
    content {
      label = labels.key
      value = labels.value
    }
  }
}

resource "docker_container" "workspace" {
  count    = data.coder_workspace.me.start_count
  image    = var.image
  name     = "coder-${data.coder_workspace_owner.me.name}-${lower(data.coder_workspace.me.name)}"
  hostname = data.coder_workspace.me.name

  # Inside the container, a Coder server on localhost is the Docker host.
  entrypoint = ["sh", "-c", replace(coder_agent.main.init_script, "/localhost|127\\.0\\.0\\.1/", "host.docker.internal")]
  env        = ["CODER_AGENT_TOKEN=${coder_agent.main.token}"]

  host {
    host = "host.docker.internal"
    ip   = "host-gateway"
  }

  volumes {
    container_path = "/home/coder"
    volume_name    = docker_volume.home.name
  }

  dynamic "labels" {
    for_each = local.labels
    content {
      label = labels.key
      value = labels.value
    }
  }
}
