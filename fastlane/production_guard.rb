# The recheck a manual production change makes after its approval (#1562, the owner's decision).
#
# A dispatch that changes production (promote, rollout, upload to production) waits for the `production`
# environment's approval, and the approval can come days later. The state the approver saw is read at dispatch
# (the production_state lane, in the snapshot job); the work job reads it again after the approval and runs
# this check first. The change is refused when, since the dispatch:
#   - the staged production release was halted (its status is halted now, and was not at dispatch); or
#   - production changed in a way that alters which release the change acts on: the staged release's
#     versionCodes differ (another release was staged, or the staged one completed and left the track), or
#     the newest versionCode on production differs.
# A change of the staged fraction alone (the daily ramp moving it) is not a replacement and does not refuse.
# A release that was already halted at dispatch is not a halt since dispatch: the change runs as dispatched, as
# before. Halt and resume are not gated and never reach this check; the caller holds the play-promote group for
# the whole run, so no halt can land between this check and the change.
#
#   ruby fastlane/production_guard.rb check BEFORE.json AFTER.json
#     exit 0: the change may run; exit 1: refused (the reason is on stderr); exit 2: usage or an unreadable state.
#
# A state file is {"newest": <versionCode or null>, "staged": null | {"codes": [..], "status": "...", "fraction": x}}.
require "json"

module ProductionGuard
  HALTED = "halted".freeze

  module_function

  # The reasons the change must not run, joined; nil when it may run.
  def refusal(before, after)
    reasons = []
    before_staged = before["staged"]
    after_staged = after["staged"]
    if after_staged && after_staged["status"] == HALTED && !(before_staged && before_staged["status"] == HALTED)
      reasons << "the staged production release was halted after the dispatch"
    end
    if codes(before_staged) != codes(after_staged) || before["newest"] != after["newest"]
      reasons << "production changed after the dispatch (it was #{describe(before)}, now #{describe(after)})"
    end
    reasons.empty? ? nil : reasons.join("; ")
  end

  def codes(staged)
    staged && Array(staged["codes"]).sort
  end

  def describe(state)
    staged = state["staged"]
    newest = state["newest"] ? "newest #{state['newest']}" : "no release"
    return "#{newest}, nothing staged" unless staged

    "#{newest}, #{staged['status']} at #{staged['codes'].join(',')}"
  end
end

if __FILE__ == $PROGRAM_NAME
  command, before_path, after_path = ARGV
  unless command == "check" && before_path && after_path
    warn "usage: production_guard.rb check BEFORE.json AFTER.json"
    exit 2
  end
  begin
    before = JSON.parse(File.read(before_path))
    after = JSON.parse(File.read(after_path))
  rescue StandardError => e
    warn "could not read the production state (#{e.class}); the change is not run"
    exit 2
  end
  reason = ProductionGuard.refusal(before, after)
  if reason
    warn "refused: #{reason}. Dispatch the action again to act on the current state."
    exit 1
  end
  puts "production is unchanged since the dispatch"
end
