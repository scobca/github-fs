#!/usr/bin/env bash
# Load into the current terminal: source /path/to/github-fs/setup-ghfs.sh

if [ -n "${BASH_VERSION:-}" ]; then
    if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
        printf 'Run this script with source: source /path/to/github-fs/setup-ghfs.sh\n' >&2
        exit 1
    fi
elif [ -n "${ZSH_VERSION:-}" ]; then
    if [[ "${ZSH_EVAL_CONTEXT:-}" != *:file ]]; then
        printf 'Run this script with source: source /path/to/github-fs/setup-ghfs.sh\n' >&2
        exit 1
    fi
else
    printf 'Source this script from bash or zsh.\n' >&2
    return 1 2>/dev/null || exit 1
fi

_ghfs_setup_environment() {
    local script_file project_directory launcher_directory token_input

    if [ -n "${ZSH_VERSION:-}" ]; then
        script_file="${(%):-%x}"
    else
        script_file="${BASH_SOURCE[0]}"
    fi
    project_directory="$(cd -- "$(dirname -- "$script_file")" && pwd -P)" || return 1
    launcher_directory="$project_directory/app/build/install/ghfs/bin"

    if [ ! -x "$launcher_directory/ghfs" ]; then
        printf 'Building the ghfs launcher...\n'
        (cd -- "$project_directory" && ./gradlew :app:installDist) || return 1
    fi

    token_input="${GITHUB_TOKEN:-}"
    if [ -z "$token_input" ]; then
        printf 'GitHub token: ' >&2
        if ! IFS= read -r -s token_input; then
            printf '\nCould not read the token. Source this script in an interactive terminal.\n' >&2
            return 1
        fi
        printf '\n' >&2
    fi
    case "$token_input" in
        *[![:space:]]*) ;;
        *) printf 'GITHUB_TOKEN must not be empty.\n' >&2; return 1 ;;
    esac

    export GITHUB_TOKEN="$token_input"
    case ":$PATH:" in
        *":$launcher_directory:"*) ;;
        *) export PATH="$launcher_directory:$PATH" ;;
    esac

    printf 'ghfs is available; GITHUB_TOKEN is set for this terminal.\n'
}

if _ghfs_setup_environment; then
    unset -f _ghfs_setup_environment
else
    unset -f _ghfs_setup_environment
    return 1
fi
