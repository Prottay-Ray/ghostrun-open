rootProject.name = "ghostrun"

// Modules are added as their phases land:
//   :core   — trace model, Mongo access, CFG model (Phase 0/1)
//   :plugin — IntelliJ replay plugin (Phase 2)
//   :agent  — ByteBuddy capture agent (Phase 5, stretch)
//   :web    — sharing service (Phase 6, stretch)
include(":core")
include(":plugin")
include(":agent")
include(":web")
