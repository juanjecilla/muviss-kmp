# frozen_string_literal: true

# What deploy-pages.yml publishes when develop's Lineup did not pass the live check (ADR 0040): the Lineup already
# being served, so the deploy neither publishes the refused one nor takes a newer one back to main's. Pages replaces
# the whole site, so "leave it alone" means fetching it. If none is served yet, main's copy goes. If the served one
# cannot be read, this raises and nothing is deployed.
#
# Usage: ruby scripts/lineup/hold.rb TARGET_DIR MAIN_COPY_DIR BASE_URL
require "fileutils"
require "json"
require_relative "needs_deploy"

module LineupHold
  module_function

  SET = %r{\Asets/[a-z0-9]+(-[a-z0-9]+)*\.json\z}.freeze

  # +served+ maps a path to the body being served, or nil when there is none.
  def call(target, main_copy, served)
    lineup = served.call("v1.json")
    files = lineup ? { "v1.json" => lineup }.merge(sets(lineup, served)) : nil

    FileUtils.rm_rf(target)
    if files
      files.each do |path, body|
        FileUtils.mkdir_p(File.dirname(File.join(target, path)))
        File.write(File.join(target, path), body)
      end
      "the Lineup being served"
    elsif File.directory?(main_copy)
      FileUtils.cp_r(main_copy, target)
      "main's Lineup, as none is served yet"
    else
      "no Lineup, as none is served yet"
    end
  end

  # The set files the served Lineup names. The path becomes a file name, so only the schema's shape passes.
  def sets(lineup, served)
    paths = JSON.parse(lineup).fetch("shelves", []).filter_map { |shelf| shelf.dig("source", "setRef") }.uniq
    paths.grep(SET).filter_map { |path| served.call(path)&.then { |body| [path, body] } }.to_h
  end
end

if $PROGRAM_NAME == __FILE__
  target, main_copy, base = ARGV
  abort "usage: hold.rb TARGET_DIR MAIN_COPY_DIR BASE_URL" unless target && main_copy && base
  puts "::warning::publishing #{LineupHold.call(target, main_copy, LineupDeploy.remote_body(base))}"
end
