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

  def test_a_hotfix_goes_to_production_at_100_when_nothing_is_staged
    r = decide(candidate: 1070102, branch: "hotfix")
    assert_equal ["production", :upload], [r[:track], r[:action]]
    assert_equal 1.0, r[:fraction]
  end

  def test_the_fraction_argument_does_not_override_a_hotfix_with_nothing_staged
    r = decide(candidate: 1070102, branch: "hotfix", fraction: 0.5)
    assert_equal 1.0, r[:fraction]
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

  # ---- a candidate whose track was chosen before the Sunday step moved its version (#1527) ----

  def track_now(requested, candidate, codes)
    PlayTarget.track_now(requested: requested, candidate: candidate, track_codes: codes)
  end

  def test_a_candidate_chosen_for_internal_follows_its_version_to_beta
    codes = { "internal" => [1080001], "beta" => [1070000, 1080001] }
    assert_equal "beta", track_now("internal", 1080002, codes)
    r = PlayTarget.decide(candidate: 1080002, branch: "release", track_codes: codes, override: "beta")
    assert_equal ["beta", :upload], [r[:track], r[:action]]
  end

  def test_another_versions_build_on_beta_moves_nothing
    assert_equal "internal", track_now("internal", 1090002, STATE)
    assert_equal "internal", track_now("internal", 1080101, "beta" => [1080001]), "1.8.1 is not 1.8.0"
    assert_equal "internal", track_now("internal", 1080002, "beta" => [1080101]), "1.8.0 is not 1.8.1"
    assert_equal "internal", track_now("internal", 1080002, {})
  end

  # A rerun of the whole run after a stage move: the code is on internal already, so it is promoted, not uploaded.
  def test_a_rerun_after_the_move_promotes_the_code_internal_already_has
    codes = { "internal" => [1080002], "beta" => [1080001] }
    assert_equal "beta", track_now("internal", 1080002, codes)
    r = PlayTarget.decide(candidate: 1080002, branch: "release", track_codes: codes, override: "beta")
    assert_equal [:promote, "internal"], [r[:action], r[:from]]
  end

  def test_only_internal_follows
    codes = { "beta" => [1080001], "production" => [1080001] }
    assert_equal "beta", track_now("beta", 1080002, codes)
    assert_equal "production", track_now("production", 1080002, codes)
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

  def test_a_hotfix_with_no_staged_production_release_ships_at_100
    r = decide(candidate: 1070102, branch: "hotfix")
    assert_equal 1.0, r[:fraction]
    assert_includes r[:reason], "100%"
  end

  def test_a_hotfix_replaces_a_staged_production_release_and_takes_its_fraction
    r = decide(candidate: 1070102, branch: "hotfix", production_staged: 0.5)
    assert_equal ["production", :upload], [r[:track], r[:action]]
    assert_equal 0.5, r[:fraction]
    assert_includes r[:reason], "replacing the staged release at 0.5"
  end

  def test_1_8_1_arriving_during_1_8_0_at_50_percent_goes_out_at_50_percent
    codes = { "production" => [1080000], "beta" => [], "internal" => [] }
    r = PlayTarget.decide(candidate: 1080101, branch: "hotfix", track_codes: codes, production_staged: 0.5)
    assert_equal :upload, r[:action]
    assert_equal 0.5, r[:fraction]
  end

  def test_a_halted_staged_release_hands_its_fraction_to_the_hotfix
    r = decide(candidate: 1070102, branch: "hotfix", production_staged: 0.2)
    assert_equal 0.2, r[:fraction]
  end

  def test_a_hotfix_below_a_staged_production_release_is_still_refused
    codes = { "production" => [1080000], "beta" => [], "internal" => [] }
    r = PlayTarget.decide(candidate: 1070102, branch: "hotfix", track_codes: codes, production_staged: 0.5)
    assert_equal :refuse, r[:action]
  end

  def test_a_release_promoted_to_production_keeps_the_ramp_fraction
    codes = { "production" => [1070000], "beta" => [1080001], "internal" => [] }
    r = PlayTarget.decide(candidate: 1080001, branch: "release", stage: "beta", track_codes: codes)
    assert_equal :noop, r[:action]
    r = PlayTarget.decide(candidate: 1080001, branch: "release", stage: "production", track_codes: codes, fraction: 0.2)
    assert_equal 0.2, r[:fraction]
  end

  def test_a_beta_upload_sets_no_fraction
    r = decide(candidate: 1080002, branch: "release", stage: "beta")
    assert_nil r[:fraction]
  end

  def test_already_on_is_true_only_for_the_exact_code_on_that_track
    codes = { "beta" => [1080001, 1080002], "production" => [1070000] }
    assert PlayTarget.already_on?(track_codes: codes, track: "beta", code: 1080002)
    assert PlayTarget.already_on?(track_codes: codes, track: "beta", code: "1080001")
    refute PlayTarget.already_on?(track_codes: codes, track: "beta", code: 1080003)
    refute PlayTarget.already_on?(track_codes: codes, track: "production", code: 1080002)
    refute PlayTarget.already_on?(track_codes: {}, track: "internal", code: 1080002)
  end

  def test_a_second_upload_of_an_on_track_code_is_a_noop_not_an_upload
    codes = { "production" => [1070102], "beta" => [], "internal" => [] }
    r = PlayTarget.decide(candidate: 1070102, branch: "hotfix", track_codes: codes)
    assert_equal :noop, r[:action]
  end

  # CodeRabbit round 3 (#1518): Play allows one versionCode per app across all tracks. A fix RC already on internal
  # must be promoted to beta, not uploaded again (the upload would be refused as a reused code).
  def test_a_code_already_on_internal_is_promoted_to_beta_not_uploaded
    state = { "internal" => [1080002], "beta" => [1080001], "production" => [1070000] }
    r = PlayTarget.decide(candidate: 1080002, branch: "release", stage: "beta", track_codes: state, override: nil)
    assert_equal :promote, r[:action]
    assert_equal "internal", r[:from]
    assert_equal "beta", r[:track]
  end

  def test_a_code_already_on_beta_is_promoted_to_production_for_a_hotfix_at_the_staged_fraction
    state = { "beta" => [1070102], "internal" => [], "production" => [1070000] }
    r = PlayTarget.decide(candidate: 1070102, branch: "hotfix", track_codes: state, production_staged: 0.5)
    assert_equal :promote, r[:action]
    assert_equal "beta", r[:from]
    assert_equal 0.5, r[:fraction]
  end

  def test_a_code_already_on_the_target_is_a_noop_even_when_another_track_has_it
    state = { "internal" => [1080002], "beta" => [1080002], "production" => [] }
    assert_equal :noop, PlayTarget.decide(candidate: 1080002, branch: "release", stage: "beta", track_codes: state)[:action]
  end

  def test_a_fresh_code_is_still_uploaded
    state = { "internal" => [1080001], "beta" => [], "production" => [] }
    r = PlayTarget.decide(candidate: 1080002, branch: "release", stage: "internal", track_codes: state)
    assert_equal :upload, r[:action]
    assert_nil r[:from]
  end
  # The promote lane's source decision (CodeRabbit round 1, #1531): production holding the candidate is checked first.
  def plan(expected:, production:, beta:, internal:, allow_internal: false)
    PlayTarget.promotion_plan(expected: expected, production_codes: production, beta_latest: beta,
                              internal_latest: internal, allow_internal: allow_internal)
  end

  def test_a_candidate_already_on_production_is_a_noop_even_after_beta_and_internal_moved_on
    assert_equal({ action: :noop }, plan(expected: 1080002, production: [1080002], beta: 1090001, internal: 1090001, allow_internal: true))
    assert_equal({ action: :noop }, plan(expected: 1080002, production: [1080002], beta: 1090001, internal: nil))
  end

  def test_a_candidate_on_beta_is_promoted_from_beta
    assert_equal({ action: :promote, source: "beta" }, plan(expected: 1080002, production: [1080001], beta: 1080002, internal: nil))
  end

  def test_a_candidate_neither_on_production_nor_beta_is_refused_naming_both_tracks
    result = plan(expected: 1080002, production: [1080001], beta: 1080001, internal: 1080002)
    assert_equal :refuse, result[:action]
    assert_includes result[:reason], "approved RC is 1080002"
    assert_includes result[:reason], "Beta track's latest is 1080001"
    refute_includes result[:reason], "internal's is", "internal is not a source unless allowed"
  end

  def test_internal_is_a_source_only_when_the_caller_allows_it
    refused = plan(expected: 1080002, production: [], beta: 1080001, internal: 1080002, allow_internal: false)
    assert_equal :refuse, refused[:action]
    assert_equal({ action: :promote, source: "internal" }, plan(expected: 1080002, production: [], beta: 1080001, internal: 1080002, allow_internal: true))
  end

  def test_without_a_code_the_source_is_beta_and_nothing_is_checked
    assert_equal({ action: :promote, source: "beta" }, plan(expected: nil, production: [], beta: nil, internal: nil))
  end

  # (c), ADR 0030: a propagated or ordinary RC goes to the track of its own line, and Play accepts it only when
  # its versionCode is above that track's newest AND above production's newest. The table pins each case.
  RC_ON_OWN_TRACK = [
    # [name, candidate, stage, track_codes, expected track, expected action, reason fragment or nil]
    ["a beta RC above beta and production uploads to beta", 1080002, "beta",
     { "production" => [1070000], "beta" => [1080001], "internal" => [] }, "beta", :upload, nil],
    ["an internal RC above internal and production uploads to internal", 1090002, "internal",
     { "production" => [1070000], "beta" => [1080001], "internal" => [1090001] }, "internal", :upload, nil],
    ["a first RC on an empty internal track uploads", 1080001, "internal",
     { "production" => [1070000], "beta" => [], "internal" => [] }, "internal", :upload, nil],
    ["an RC below its own track's newest is refused on that track", 1080001, "internal",
     { "production" => [1070000], "beta" => [], "internal" => [1090001] }, "internal", :refuse, "internal's newest 1090001"],
    ["a beta RC below production's newest is refused by name, not uploaded", 1060500, "beta",
     { "production" => [1070000], "beta" => [], "internal" => [] }, "beta", :refuse, "production's newest 1070000"],
    ["an internal RC below production's newest is refused too", 1060500, "internal",
     { "production" => [1070000], "beta" => [], "internal" => [] }, "internal", :refuse, "production's newest 1070000"],
    ["an RC already on its own track is a noop", 1080001, "beta",
     { "production" => [1070000], "beta" => [1080001], "internal" => [] }, "beta", :noop, nil],
    ["a beta RC below beta's newest is refused on beta even when internal is higher", 1080001, "beta",
     { "production" => [1070000], "beta" => [1080002], "internal" => [1090001] }, "beta", :refuse, "beta's newest 1080002"],
  ].freeze

  def test_rc_on_its_own_track_table
    RC_ON_OWN_TRACK.each do |name, candidate, stage, state, track, action, fragment|
      r = PlayTarget.decide(candidate: candidate, branch: "release", stage: stage, track_codes: state)
      assert_equal [track, action], [r[:track], r[:action]], name
      assert_includes r[:reason], fragment, name if fragment
    end
  end

  def test_a_refused_rc_names_the_track_it_was_placed_on
    r = PlayTarget.decide(candidate: 1060500, branch: "release", stage: "beta",
                          track_codes: { "production" => [1070000], "beta" => [], "internal" => [] })
    assert_equal "beta", r[:track]
    assert_includes r[:reason], "needs a person"
  end
end
