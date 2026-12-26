# The track refusal probe (#1553, #1554): one AAB uploaded into a Play edit that is
# validated and never committed, to see whether Play refuses its versionCode. It
# skips PlayTarget on purpose (that is our rule, not Play's) and sends no listing
# and no changelog. Pure Ruby with the upload and the manifest read injected, so
# fastlane/test/play_probe_test.rb runs it without a credential.
require "open3"

module PlayProbe
  # Never production: the probes only ever name a testing track (the plan's zero-impact rules).
  TRACKS = %w[internal beta].freeze

  Refused = Class.new(StandardError)

  module_function

  def run(track:, aab:, version_code:, read_code:, upload:)
    raise Refused, "pass track:<internal|beta>" unless TRACKS.include?(track)
    raise Refused, "pass aab:<the candidate's .aab>" if aab.to_s.empty?
    raise Refused, "No AAB at #{aab}" unless File.file?(aab)
    raise Refused, "pass version_code:<the code the AAB must carry>" unless version_code.to_s.match?(/\A\d+\z/)

    expected = Integer(version_code.to_s, 10)
    actual = read_code.call(aab)
    raise Refused, "the AAB's versionCode is #{actual}, not the expected #{expected}; nothing was sent" unless actual == expected

    upload.call(
      track: track,
      aab: aab,
      validate_only: true,
      # Fixed: the refusal being probed is about a rollout, so a draft (PLAY_RELEASE_STATUS) could pass for the wrong reason.
      release_status: "completed",
      skip_upload_apk: true,
      skip_upload_metadata: true,
      skip_upload_changelogs: true,
      skip_upload_images: true,
      skip_upload_screenshots: true,
    )
  end

  # The versionCode in the bundle's own manifest, not the repo's version (the plan's second trap).
  def manifest_version_code(aab, run: method(:capture))
    output, success = run.call("bundletool", "dump", "manifest", "--bundle=#{aab}", "--xpath=/manifest/@android:versionCode")
    raise Refused, "bundletool could not read the AAB's manifest" unless success

    code = output.strip
    raise Refused, "bundletool gave no single versionCode for the AAB" unless code.match?(/\A\d+\z/)

    Integer(code, 10)
  rescue Errno::ENOENT
    raise Refused, "bundletool is not installed (brew install bundletool); the AAB's versionCode cannot be read"
  end

  def capture(*cmd)
    output, status = Open3.capture2(*cmd)
    [output, status.success?]
  end
end
