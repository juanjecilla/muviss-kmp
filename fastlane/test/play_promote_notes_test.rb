# The upload job's release notes (#1531, CodeRabbit round 2). A fresh candidate dispatched from develop has
# its notes only on its tag, so the job reads them from there before the lane's notes check. A candidate
# already on Play never reaches that check: the lane's noop and promote paths stage nothing.
#   ruby fastlane/test/play_promote_notes_test.rb
require "minitest/autorun"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class PlayPromoteNotesTest < Minitest::Test
  def upload_script
    job = YAML.load_file(File.join(REPO, ".github/workflows/play-promote.yml")).dig("jobs")
    step = job.values.flat_map { |j| j["steps"] }.find { |s| s["name"] == "Run fastlane" }
    step["run"][/^\s*upload\)\n(.*?);;/m, 1] || flunk("no upload branch in the run script")
  end

  def test_the_tag_is_fetched_before_the_notes_are_read
    script = upload_script
    fetch = script.index('git fetch --no-tags --quiet origin "+refs/tags/$TAG:refs/tags/$TAG"')
    notes = script.index('scripts/release/candidate-notes.sh "$TAG"')
    refute_nil fetch, "the upload job must fetch the candidate's tag"
    refute_nil notes, "the upload job must write the candidate's notes from its tag"
    assert fetch < notes, "the tag must be fetched before the notes are read from it"
  end

  def test_the_notes_are_written_before_the_lane_runs
    script = upload_script
    notes = script.index("candidate-notes.sh")
    lane = script.index("bundle exec fastlane android upload")
    assert notes < lane, "the notes must be in the checkout before the upload lane checks them"
  end

  def test_the_notes_come_from_the_dispatch_checkouts_code_not_replaced
    # The checkout stays at the dispatch ref: the script writes only the candidate's notes directory.
    script = File.read(File.join(REPO, "scripts/release/candidate-notes.sh"))
    assert_includes script, 'dir="fastlane/release-notes/$version"'
    refute_match(/git checkout|git reset|git switch/, script)
  end

  def test_the_lane_stages_notes_only_on_the_upload_path
    # A noop (already on the track) and a promote (already on another track) stage no notes, so a candidate
    # already on Play never needs them in the checkout. Only the upload path reads them.
    fastfile = File.read(File.join(REPO, "fastlane/Fastfile"))
    block = fastfile[/case decision\[:action\]\n(.*?)^    end$/m, 1] || flunk("no case on decision[:action]")
    noop = block[/when :noop\n(.*?)(?=^    (?:when|else)\b)/m, 1] || flunk("no noop branch")
    promote = block[/when :promote\n(.*?)(?=^    (?:when|else)\b)/m, 1] || flunk("no promote branch")
    upload = block[/^    else\n(.*)\z/m, 1] || flunk("no upload branch")
    refute_includes noop, "stage_changelogs!", "a noop must not read the notes"
    refute_includes promote, "stage_changelogs!", "a promote must not read the notes"
    assert_includes upload, "stage_changelogs!", "the upload path still stages the notes"
  end
end
