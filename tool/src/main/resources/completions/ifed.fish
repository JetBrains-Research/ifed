# ifed fish completion
# Commands: task data server agent upgrade completions

set -l commands task data server agent upgrade completions
set -l task_commands new run wait status test view
set -l data_commands spec set list info read

# Disable file completions by default
complete -c ifed -f

# Top-level commands
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a task -d "Federated task commands"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a data -d "Dataset management commands"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a server -d "Start IFED server"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a agent -d "Start IFED agent"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a upgrade -d "Upgrade ifed to latest version"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a completions -d "Install shell completions"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -s v -l version -d "Show version"

# task subcommands
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a new -d "Create new task directory"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a run -d "Run federated compute task"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a wait -d "Wait for task result"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a status -d "Get task status"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a test -d "Run test() from Plan.kt"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a view -d "View deserialized state"

# task new
complete -c ifed -n "__fish_seen_subcommand_from new" -s t -l type -d "Task type" -a "kotlin"
complete -c ifed -n "__fish_seen_subcommand_from new" -F

# task run
complete -c ifed -n "__fish_seen_subcommand_from run" -l server -d "IFED server endpoint"
complete -c ifed -n "__fish_seen_subcommand_from run" -l wait -d "Wait for completion"
complete -c ifed -n "__fish_seen_subcommand_from run" -l no-cleanup -d "Keep temporary files"
complete -c ifed -n "__fish_seen_subcommand_from run" -s i -l in -d "Init state file" -F
complete -c ifed -n "__fish_seen_subcommand_from run" -s o -l out -d "Result state file" -F
complete -c ifed -n "__fish_seen_subcommand_from run" -F

# task wait
complete -c ifed -n "__fish_seen_subcommand_from wait" -l server -d "IFED server endpoint"
complete -c ifed -n "__fish_seen_subcommand_from wait" -l out -d "Result file path" -F

# task status
complete -c ifed -n "__fish_seen_subcommand_from status" -l server -d "IFED server endpoint"

# task test
complete -c ifed -n "__fish_seen_subcommand_from test" -F

# task view
complete -c ifed -n "__fish_seen_subcommand_from view" -F

# data subcommands
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a spec -d "Generate dataset YAML template"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a set -d "Create dataset from YAML spec"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a list -d "List datasets"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a info -d "Show dataset info"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a read -d "Read dataset records"

# data set/list/info/read (file args)
complete -c ifed -n "__fish_seen_subcommand_from set list info read" -F

# data read
complete -c ifed -n "__fish_seen_subcommand_from read" -s n -l limit -d "Max records"

# server
complete -c ifed -n "__fish_seen_subcommand_from server" -s p -l port -d "HTTP port"
complete -c ifed -n "__fish_seen_subcommand_from server" -l work-dir -d "Working directory" -F
complete -c ifed -n "__fish_seen_subcommand_from server" -l debug -d "Enable debug logging"

# agent
complete -c ifed -n "__fish_seen_subcommand_from agent" -l population -d "Population name"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l debug -d "Enable debug logging"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l version -d "Agent version"
complete -c ifed -n "__fish_seen_subcommand_from agent" -F

# upgrade
complete -c ifed -n "__fish_seen_subcommand_from upgrade" -s f -l force -d "Force reinstall"

# completions
complete -c ifed -n "__fish_seen_subcommand_from completions" -l shell -d "Shell type" -a "bash zsh fish"
complete -c ifed -n "__fish_seen_subcommand_from completions" -l print -d "Print to stdout"
