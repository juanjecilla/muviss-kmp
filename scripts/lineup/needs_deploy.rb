# frozen_string_literal: true

# Decides whether lineup-schedule.yml starts a Pages deploy (ADR 0040): prints true or false.
#
# True only when the dated shelves on show would differ between the Lineup on develop and the one being served, today
# or tomorrow (UTC). Tomorrow, because a date begins up to 14 hours before it does in UTC. So a dated shelf merged ahead of time goes live for
# its dates, and one that was changed or dropped is corrected, while the start or end of a shelf that is already
# published needs no deploy: the app reads the dates itself. An edit to an undated shelf never answers true; that is
# what the manual run is for.
#
# Usage: ruby scripts/lineup/needs_deploy.rb LINEUP_DIR BASE_URL
require "json"
require "net/http"
require "time"
require "uri"
require_relative "window"

module LineupDeploy
  module_function

  # +develop+ and +served+ map a path ("v1.json", "sets/x.json") to parsed JSON, or nil when there is none.
  def needed?(develop, served, today)
    [today, today + 1].any? { |day| on_show(develop, day) != on_show(served, day) }
  end

  # The dated shelves +day+ shows, in order, each with the set it draws from.
  def on_show(read, day)
    shelves = read.call("v1.json")&.fetch("shelves", nil) || []
    shelves.select { |s| LineupWindow.dated?(s) && LineupWindow.active?(s, day) }.map do |shelf|
      set = shelf.dig("source", "setRef")
      [shelf, set && read.call(set)]
    end
  end

  def local(dir)
    lambda do |path|
      file = File.join(dir, path)
      JSON.parse(File.read(file)) if File.file?(file)
    end
  end

  # What is live, parsed.
  def remote(base)
    read = remote_body(base)
    ->(path) { read.call(path)&.then { |body| JSON.parse(body) } }
  end

  # What is live, byte for byte. A 404 is "not published"; any other failure raises, so an outage never starts a
  # deploy (and hold.rb never publishes over a Lineup it could not read).
  def remote_body(base)
    lambda do |path|
      response = Net::HTTP.get_response(URI("#{base}/#{path}"))
      next nil if response.is_a?(Net::HTTPNotFound)
      raise "#{path} answered #{response.code}" unless response.is_a?(Net::HTTPSuccess)

      response.body.dup.force_encoding("UTF-8")
    end
  end
end

if $PROGRAM_NAME == __FILE__
  dir, base = ARGV
  abort "usage: needs_deploy.rb LINEUP_DIR BASE_URL" unless dir && base
  puts LineupDeploy.needed?(LineupDeploy.local(dir), LineupDeploy.remote(base), Time.now.utc.to_date)
end
