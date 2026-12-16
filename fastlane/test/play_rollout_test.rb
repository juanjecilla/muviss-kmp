require "minitest/autorun"
require_relative "../play_rollout"

class PlayRolloutTest < Minitest::Test
  def test_target_follows_the_ramp
    assert_equal 0.2, PlayRollout.target(0)
    assert_equal 0.2, PlayRollout.target(1.9)
    assert_equal 0.5, PlayRollout.target(2)
    assert_equal 0.5, PlayRollout.target(3.99)
    assert_equal 1.0, PlayRollout.target(4)
    assert_equal 1.0, PlayRollout.target(30)
  end

  def test_negative_age_has_no_target
    assert_nil PlayRollout.target(-1)
  end

  def test_raises_an_in_progress_release
    assert_equal ["inProgress", 0.5], PlayRollout.next_step(status: "inProgress", fraction: 0.2, age_days: 2.5)
  end

  def test_completes_at_the_last_step
    assert_equal ["completed", nil], PlayRollout.next_step(status: "inProgress", fraction: 0.5, age_days: 4)
  end

  def test_never_lowers_a_fraction_a_human_raised
    assert_nil PlayRollout.next_step(status: "inProgress", fraction: 0.8, age_days: 2)
  end

  def test_leaves_a_halted_release_alone
    assert_nil PlayRollout.next_step(status: "halted", fraction: 0.2, age_days: 10)
  end

  def test_leaves_completed_and_draft_releases_alone
    assert_nil PlayRollout.next_step(status: "completed", fraction: nil, age_days: 10)
    assert_nil PlayRollout.next_step(status: "draft", fraction: nil, age_days: 10)
  end

  def test_same_fraction_is_a_no_op
    assert_nil PlayRollout.next_step(status: "inProgress", fraction: 0.2, age_days: 1)
  end

  # Supersede identity (the lane marks a displaced release only when it is another release)
  RC1 = 1_080_001 # 1.8.0-rc1
  RC2 = 1_080_002 # 1.8.0-rc2

  def test_an_rc_over_its_own_release_displaces_nothing
    assert PlayRollout.same_release?(RC1, RC2)
    assert_nil PlayRollout.displaced_code([RC1], RC2)
  end

  def test_an_upload_of_the_same_code_displaces_nothing
    assert_nil PlayRollout.displaced_code([RC2], RC2)
  end

  def test_a_hotfix_over_1_8_0_displaces_1_8_0
    hotfix_1_7_1 = 1_070_102 # 1.7.1-rc2
    refute PlayRollout.same_release?(RC1, hotfix_1_7_1)
    assert_equal RC1, PlayRollout.displaced_code([RC1], hotfix_1_7_1)
  end

  def test_1_8_1_over_1_8_0_displaces_1_8_0
    hotfix_1_8_1 = 1_080_100 # 1.8.1-rc0 (codes of a hotfix's own rc)
    refute PlayRollout.same_release?(RC1, hotfix_1_8_1)
    assert_equal RC1, PlayRollout.displaced_code([RC1], hotfix_1_8_1)
  end

  def test_nothing_staged_displaces_nothing
    assert_nil PlayRollout.displaced_code([], RC2)
    assert_nil PlayRollout.displaced_code(nil, RC2)
  end

  def test_tag_for_inverts_the_version_code_formula
    assert_equal "v1.1.0", PlayRollout.tag_for(1_010_004)
    assert_equal "v2.13.7", PlayRollout.tag_for(2_130_799)
    assert_equal "v1.0.0", PlayRollout.tag_for("1000001")
  end

  def test_tag_for_a_code_from_before_the_formula_is_unknown
    assert_nil PlayRollout.tag_for(187)
    assert_nil PlayRollout.tag_for(nil)
  end
end
