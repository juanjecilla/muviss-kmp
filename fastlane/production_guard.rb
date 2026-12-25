# The recheck a manual production change makes after its approval (#1562, the owner's decision).
#
# A dispatch that changes production (promote, rollout, upload to production) waits for the `production`
# environment's approval, and the approval can come days later. The state the approver saw is the baseline the
# snapshot job read for this run (the production_state lane): the first successful read of the run, shortly after
# the dispatch, not the dispatch instant. The work job reads production again after the approval and runs this
# check first. The change is refused when, since that baseline:
#   - the staged production release is halted now and was not halted in the baseline; or
#   - production changed in a way that alters which release the change acts on: the staged release's
#     versionCodes differ (another release was staged, or the staged one completed and left the track), or
#     the newest versionCode on production differs.
# A change made between the dispatch and the baseline read is part of the baseline: this check cannot see it, and
# it does not refuse on it. A change of the staged fraction alone (the daily ramp moving it) is not a replacement and
# does not refuse. A release already halted in the baseline is not a halt since it: the change runs as dispatched.
# An upload names the versionCode it was asked to put on production (--own). When production already holds exactly
# that build, as its newest code and as the only code of the staged release if one is staged, the change is accepted
# whatever the baseline was (#1614, the owner's decision): it is a retry of an upload that reached Play and was
# interrupted before its bookkeeping. The upload lane does nothing on Play then and finishes the pending supersede
# marks. A versionCode is one build on Play, so no other build matches; its fraction and a halt since do not matter,
# because the lane changes neither. Only an upload may pass it: a rollout or a promote does change Play in that state.
# Halt and resume are not gated and never reach this check. The work job holds the play-promote group for its whole
# run, so no halt can land between this check and the change.
#
#   ruby fastlane/production_guard.rb check BEFORE.json AFTER.json [--own VERSION_CODE]
#     exit 0: the change may run; exit 1: refused (the reason is on stderr); exit 2: usage or an unreadable state.
#
# A state file is {"newest": <versionCode or null>, "staged": null | {"codes": [..], "status": "...", "fraction": x}}.
# Both keys are required (the production_state lane always writes them); a state without them, one that is not an
# object, or one whose values have another type (newest not an integer, codes not all integers, status not a string)
# is unreadable (exit 2), never a refusal.
require "json"

module ProductionGuard
  HALTED = "halted".freeze

  module_function

  # Whether a parsed state has the shape refusal reads: an object with both keys, newest an integer or null, staged
  # null or an object with integer codes and a string status. Anything else would compare wrongly or raise in refusal
  # (codes of mixed types cannot be sorted), so it is unreadable rather than a refusal.
  def readable?(state)
    return false unless state.is_a?(Hash) && state.key?("newest") && state.key?("staged")
    return false unless state["newest"].nil? || state["newest"].is_a?(Integer)

    staged = state["staged"]
    staged.nil? || (staged.is_a?(Hash) && integers?(staged["codes"]) && staged["status"].is_a?(String))
  end

  def integers?(value)
    value.is_a?(Array) && value.all? { |code| code.is_a?(Integer) }
  end

  # Whether production already is the build this upload was asked for: own is its newest code, and nothing else is staged.
  def holds_own?(state, own)
    return false if own.nil? || state["newest"] != own

    state["staged"].nil? || codes(state["staged"]) == [own]
  end

  # The reasons the change must not run, joined; nil when it may run. own is the versionCode an upload ships, or nil.
  def refusal(before, after, own: nil)
    return nil if holds_own?(after, own)

    reasons = []
    before_staged = before["staged"]
    after_staged = after["staged"]
    if after_staged && after_staged["status"] == HALTED && !(before_staged && before_staged["status"] == HALTED)
      reasons << "the staged production release was halted after the snapshot"
    end
    if codes(before_staged) != codes(after_staged) || before["newest"] != after["newest"]
      reasons << "production changed after the snapshot (it was #{describe(before)}, now #{describe(after)})"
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
  command, before_path, after_path, flag, own_text, *rest = ARGV
  own_valid = flag.nil? || (flag == "--own" && own_text.to_s.match?(/\A[1-9]\d*\z/))
  unless command == "check" && before_path && after_path && own_valid && rest.empty?
    warn "usage: production_guard.rb check BEFORE.json AFTER.json [--own VERSION_CODE]"
    exit 2
  end
  begin
    before = JSON.parse(File.read(before_path))
    after = JSON.parse(File.read(after_path))
  rescue StandardError => e
    warn "could not read the production state (#{e.class}); the change is not run"
    exit 2
  end
  unless ProductionGuard.readable?(before) && ProductionGuard.readable?(after)
    warn "could not read the production state (not a state object with an integer newest and a staged release of " \
         "integer codes and a string status); the change is not run"
    exit 2
  end
  own = own_text && Integer(own_text, 10)
  reason = ProductionGuard.refusal(before, after, own: own)
  if reason
    warn "refused: #{reason}. Dispatch the action again to act on the current state."
    exit 1
  end
  if ProductionGuard.holds_own?(after, own)
    puts "production already holds #{own}, the build this upload was asked for; only its bookkeeping is left"
  else
    puts "production is unchanged since the snapshot"
  end
end
