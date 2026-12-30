# Staged-rollout policy for Google Play production (ADR 0025), kept apart from
# the Fastfile so it can be unit-tested without credentials:
#   docker run --rm -v "$PWD":/w -w /w ruby:3.3 ruby fastlane/test/play_rollout_test.rb
#
# The ramp is a function of the release tag's age, not of stored state: the
# daily cron (play-rollout-ramp.yml) recomputes the target every run and only
# ever raises the fraction. A halted release is never touched — halting is how
# a human stops the ramp, and resuming is a separate, deliberate action.
module PlayRollout
  # [minimum age in days, user fraction]. Day 0 is what `promote` sets.
  RAMP = [[0, 0.2], [2, 0.5], [4, 1.0]].freeze

  IN_PROGRESS = "inProgress".freeze
  HALTED = "halted".freeze
  COMPLETED = "completed".freeze
  DRAFT = "draft".freeze

  module_function

  def target(age_days)
    step = RAMP.select { |min_age, _| age_days >= min_age }.last
    step && step[1]
  end

  # What the release should become, or nil to leave it alone.
  # Returns [status, user_fraction]; a completed release carries no fraction.
  def next_step(status:, fraction:, age_days:)
    return nil unless status == IN_PROGRESS

    goal = target(age_days)
    return nil if goal.nil? || goal <= fraction.to_f

    goal >= 1.0 ? [COMPLETED, nil] : [IN_PROGRESS, goal]
  end

  # Codes below this predate ADR 0030's formula (they were commit counts).
  FORMULA_FLOOR = 1_000_000

  # The release tag a production versionCode was built for (the inverse of
  # scripts/release/version-code.sh), or nil for a code from before the
  # formula. With several versions in flight the newest tag is not always the
  # one in production: a newer version can be tagged while Play still rolls
  # out the older one, so the ramp must time and close the release Play has.
  def tag_for(version_code)
    code = Integer(version_code, exception: false)
    return nil if code.nil? || code < FORMULA_FLOOR

    "v#{code / 1_000_000}.#{code / 10_000 % 100}.#{code / 100 % 100}"
  end

  # Whether two versionCodes are the same release (1.8.0-rc1 and 1.8.0-rc2 both are 1.8.0). Codes below the formula's
  # floor are never the same release.
  def self.same_release?(code_a, code_b)
    tag = tag_for(code_a)
    !tag.nil? && tag == tag_for(code_b)
  end

  # The production code a change displaces: the staged release's newest code, unless it is the same release as the
  # change (an rc over its own release displaces nothing, so the release is not superseded by itself).
  def self.displaced_code(staged_codes, code)
    displaced = Array(staged_codes).max
    return nil if displaced.nil? || same_release?(displaced, code)

    displaced
  end
end
