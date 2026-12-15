if [[ ${POULEDROID_TEST_CAPTURE_SCRIPT_DIR:-} == 1 ]]; then
  trap 'if [[ ${SCRIPT_DIR+x} ]]; then trap - DEBUG; printf "__SCRIPT_DIR__%s\n" "$SCRIPT_DIR"; exit 0; fi' DEBUG
fi
