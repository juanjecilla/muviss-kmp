# The validate-only Play probe (#1553, #1554) with a fake Supply upload and a fake
# bundletool: nothing here touches Play. Run with
#   ruby fastlane/test/play_probe_test.rb
require "minitest/autorun"
require "tmpdir"
require_relative "../play_probe"

class PlayProbeTest < Minitest::Test
  def setup
    @dir = Dir.mktmpdir
    @aab = File.join(@dir, "app.aab")
    File.write(@aab, "not a real bundle")
    @uploads = []
  end

  def teardown = FileUtils.remove_entry(@dir)

  def probe(track: "internal", aab: @aab, version_code: "1080003", code: "1080003\n", read_code: nil)
    PlayProbe.run(
      track: track, aab: aab, version_code: version_code,
      read_code: read_code || ->(path) { PlayProbe.manifest_version_code(path, run: ->(*) { [code, true] }) },
      upload: ->(params) { @uploads << params },
    )
  end

  def refused(**args)
    error = assert_raises(PlayProbe::Refused) { probe(**args) }
    assert_empty @uploads, "nothing is sent to Play"
    error.message
  end

  # The whole argument list: validate-only, the track, the AAB, and nothing that would stage a listing, promote or
  # roll out. release_status is fixed, so a draft-only PLAY_RELEASE_STATUS cannot hide the refusal being probed.
  def test_the_upload_is_validate_only_and_carries_the_bundle_alone
    %w[internal beta].each do |track|
      probe(track: track)
      assert_equal(
        { track: track, aab: @aab, validate_only: true, release_status: "completed", skip_upload_apk: true,
          skip_upload_metadata: true, skip_upload_changelogs: true, skip_upload_images: true,
          skip_upload_screenshots: true },
        @uploads.last,
      )
    end
  end

  def test_only_internal_and_beta_are_probed
    [nil, "", "production", "Internal", "wear:production"].each do |track|
      assert_match(/track:<internal\|beta>/, refused(track: track), track.inspect)
    end
  end

  def test_the_aab_must_exist
    assert_match(/aab:/, refused(aab: nil))
    assert_match(/No AAB at/, refused(aab: File.join(@dir, "missing.aab")))
  end

  def test_the_expected_code_is_required_and_must_be_a_number
    [nil, "", "1.8.0", "108000x"].each { |code| assert_match(/version_code:/, refused(version_code: code), code.inspect) }
  end

  def test_a_manifest_with_another_code_is_refused
    assert_match(/1080002.*not the expected 1080003/, refused(code: "1080002\n"))
  end

  def test_an_unreadable_manifest_is_refused
    ["", "error: no such file\n", "1080003\n1080004\n"].each do |out|
      assert_match(/versionCode/, refused(code: out), out.inspect)
    end
    assert_match(/bundletool/, refused(read_code: ->(path) { PlayProbe.manifest_version_code(path, run: ->(*) { ["1080003", false] }) }))
    missing = ->(path) { PlayProbe.manifest_version_code(path, run: ->(*) { raise Errno::ENOENT }) }
    assert_match(/bundletool is not installed/, refused(read_code: missing))
  end

  def test_bundletool_is_asked_for_the_bundles_own_version_code
    calls = []
    PlayProbe.manifest_version_code(@aab, run: ->(*cmd) { calls << cmd; ["1\n", true] })
    assert_equal [["bundletool", "dump", "manifest", "--bundle=#{@aab}", "--xpath=/manifest/@android:versionCode"]], calls
  end

  # The plan's first trap: the upload lane would test our rule (PlayTarget), stage listings and mark supersedes.
  def test_the_probe_lane_calls_supply_directly
    lane = File.read(File.expand_path("../Fastfile", __dir__))[/  lane :probe do.*?\n  end\n/m]
    refute_nil lane, "the probe lane exists"
    assert_includes lane, "PlayProbe.run("
    assert_includes lane, "upload_to_play_store("
    %w[PlayTarget stage_changelogs! release_promote metadata_path track_promote_to].each { |name| refute_includes lane, name }
  end
end
