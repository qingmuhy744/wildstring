pub use cast_airplay2::discovery::{probe_airplay_devices, AirPlayProbeDevice};

#[cfg(test)]
mod tests {
    use cast_airplay2::discovery::{
        clean_instance_name, parse_airplay_features_u64, summarize_airplay_features,
        RAOP_SERVICE_TYPE,
    };

    #[test]
    fn parses_split_airplay2_feature_masks_and_names() {
        let mask = parse_airplay_features_u64("0x445F8A00,0x1C340").unwrap();
        assert_eq!(mask, 0x0001_C340_445F_8A00);
        let flags = summarize_airplay_features(mask);
        assert!(flags.iter().any(|f| f == "bit9:audio"));
        assert!(flags.iter().any(|f| f == "bit48:transient_pairing"));

        assert_eq!(
            clean_instance_name(
                "001122334455@Edifier S260._raop._tcp.local.",
                RAOP_SERVICE_TYPE
            ),
            "Edifier S260"
        );
    }
}
