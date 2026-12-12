# Table tests for fastlane/play_target.rb. Run: ruby fastlane/test/play_target_test.rb
require "minitest/autorun"
require_relative "../play_target"

class PlayTargetTest < Minitest::Test
  # The state the owner described on 2026-12-12: production 1.7.0, beta 1.8.0-rc1,
  # internal 1.9.0-rc1.
  STATE = {
    "production" => [1070000],
    "beta" => [1080001],
    "internal" => [1090001],
  }.freeze

  def decide(**opts)
    PlayTarget.decide(track_codes: STATE, **opts)
  end

  def test_a_fix_on_1_9_0_goes_to_internal
    r = decide(candidate: 1090002, branch: "release", stage: "internal")
    assert_equal ["internal", :upload], [r[:track], r[:action]]
  end

  def test_a_fix_on_1_8_0_goes_to_beta_and_leaves_internal_alone
    r = decide(candidate: 1080002, branch: "release", stage: "beta")
    assert_equal ["beta", :upload], [r[:track], r[:action]]
  end

  def test_a_fix_on_1_8_0_during_internal_stage_is_refused_on_internal_not_beta
    # 1.8.0's stage is internal only if it was never beta; the refusal names the track
    r = decide(candidate: 1080002, branch: "release", stage: "internal")
    assert_equal :refuse, r[:action]
    assert_includes r[:reason], "below internal's newest 1090001"
  end

  def test_a_hotfix_goes_to_production_staged
    r = decide(candidate: 1070102, branch: "hotfix")
    assert_equal ["production", :upload], [r[:track], r[:action]]
    assert_includes r[:reason], "at 0.2"
  end

  def test_a_hotfix_can_fraction_differ
    r = decide(candidate: 1070102, branch: "hotfix", fraction: 0.5)
    assert_includes r[:reason], "at 0.5"
  end

  def test_a_hotfix_overridden_to_a_shadowed_track_is_refused_with_a_named_reason
    r = decide(candidate: 1070102, branch: "hotfix", override: "internal")
    assert_equal :refuse, r[:action]
    assert_equal "internal", r[:track]
    assert_includes r[:reason], "1070102"
    assert_includes r[:reason], "1090001"
  end

  def test_a_hotfix_overridden_to_beta_is_shadowed_by_1_8_0_rc1
    r = decide(candidate: 1070102, branch: "hotfix", override: "beta")
    assert_equal ["beta", :refuse], [r[:track], r[:action]]
    assert_includes r[:reason], "1080001"
  end

  def test_a_hotfix_overridden_to_production_uploads_above_1_7_0
    r = decide(candidate: 1070102, branch: "hotfix", override: "production")
    assert_equal ["production", :upload], [r[:track], r[:action]]
  end

  def test_promoting_an_already_on_target_release_is_a_noop
    r = decide(candidate: 1090001, branch: "release", stage: "internal")
    assert_equal :noop, r[:action]
    assert_equal "internal", r[:track]
  end

  def test_a_release_that_reached_production_is_a_noop_there
    r = decide(candidate: 1070000, branch: "release", stage: "production")
    assert_equal :noop, r[:action]
  end

  def test_an_empty_track_accepts_any_code
    r = PlayTarget.decide(candidate: 1070102, branch: "hotfix", track_codes: {})
    assert_equal :upload, r[:action]
  end

  def test_the_explicit_override_wins_over_the_stage
    r = decide(candidate: 1090002, branch: "release", stage: "internal", override: "beta")
    assert_equal ["beta", :upload], [r[:track], r[:action]]
  end

  def test_an_unknown_track_or_branch_or_stage_is_an_error
    assert_raises(ArgumentError) { decide(candidate: 1, branch: "release", override: "alpha") }
    assert_raises(ArgumentError) { decide(candidate: 1, branch: "feature") }
    assert_raises(ArgumentError) { decide(candidate: 1, branch: "release", stage: "nope") }
  end

  def test_a_code_equal_to_the_newest_on_another_track_is_not_shadowed
    # 1080001 is on beta; internal's newest is 1090001, so beta is open to 1080001 only as a noop
    r = decide(candidate: 1080001, branch: "release", stage: "beta")
    assert_equal :noop, r[:action]
  end
end
