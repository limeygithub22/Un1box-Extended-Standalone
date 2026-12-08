//! The iPhone 4S's (n94ap, S5L8940) NAND: blank PPN media, as the A5 IOP serves it (hw/arm/s5l8940_iop.c).
//!
//! The 4S has no SPI NOR and its kernel's NAND layer needs PPN pages: two channels with one chip enable each, two
//! CAUs per chip, 1064 blocks per CAU of 256 pages of 16 KiB and 64 bytes of meta (four 4 KiB logical pages, 16
//! bytes of meta each), the geometry kboot's A6_PPN row writes into the DeviceTree and the IOP model reports.
//! A K48 store (4 KiB pages, 128 per block, 4096 blocks) puts every page where this kernel's driver never looks.
//!
//! The store is left unformatted: the 4S's FTL comes up on blank media and formats it itself (the keybag boot
//! carries nand-enable-reformat=1), so the bake writes no filesystem here. Files are hole-only and sized to the
//! geometry, stored XOR 0xff as the IOP reads them, so a hole reads as an erased page.
use crate::error::Result;
use crate::posio;
use std::path::Path;

pub const PAGE_BYTES: usize = 16_384;
pub const SPARE_BYTES: usize = 64;
pub const PAGES_PER_BLOCK: usize = 256;
pub const BLOCKS_PER_CE: usize = 2128;
pub const BUSES: usize = 2;
pub const CE_PER_BUS: usize = 1;
/// AppleIOPFMI prints this on the nub: "PPN" and the spec version, as the 4S's DT device-readid carries it.
pub const CHIP_ID: &str = "0x014E5050";
pub const RECORD_BYTES: usize = PAGE_BYTES + SPARE_BYTES;

/// One chip's bytes: 2128 blocks x 256 pages x (16 KiB + 64).
pub fn chip_bytes() -> u64 {
    (BLOCKS_PER_CE * PAGES_PER_BLOCK * RECORD_BYTES) as u64
}

/// geometry.json: the keys the container packer and the model read, in FirmwareKit's shape.
pub fn geometry() -> String {
    format!(
        "{{\n  \"page_bytes\": {PAGE_BYTES},\n  \"spare_bytes\": {SPARE_BYTES},\n  \"pages_per_block\": \
         {PAGES_PER_BLOCK},\n  \"blocks_per_ce\": {BLOCKS_PER_CE},\n  \"ce_per_bus\": {CE_PER_BUS},\n  \"buses\": \
         {BUSES},\n  \"chip_id\": \"{CHIP_ID}\",\n  \"storage_format\": \"nand-xor-ff-v2\",\n  \"layout\": \
         \"ppn-blank\"\n}}\n"
    )
}

/// Write blank PPN media into `dir` (which must not hold a store yet): geometry.json and one sized, hole-only
/// file per chip enable, bus<b>-ce<c>.pages.
pub fn create(dir: &Path) -> Result<()> {
    let path = dir.join("geometry.json");
    if path.exists() {
        return Err(crate::internal!("{} exists; the store step needs an empty directory", dir.display()));
    }
    std::fs::create_dir_all(dir).map_err(|e| crate::internal!("{}: {e}", dir.display()))?;
    std::fs::write(&path, geometry()).map_err(|e| crate::internal!("{}: {e}", path.display()))?;
    for bus in 0..BUSES {
        for ce in 0..CE_PER_BUS {
            let path = dir.join(format!("bus{bus}-ce{ce}.pages"));
            let f = posio::create_sparse(&path).map_err(|e| crate::internal!("{}: {e}", path.display()))?;
            f.set_len(chip_bytes()).map_err(|e| crate::internal!("{}: {e}", path.display()))?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(tag: &str) -> std::path::PathBuf {
        let d = std::env::temp_dir().join(format!("n94nand-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        d
    }

    #[test]
    fn chip_size_matches_the_record() {
        assert_eq!(chip_bytes(), 2128 * 256 * (16_384 + 64));
        assert_eq!(chip_bytes(), 8_960_344_064);
    }

    #[test]
    fn geometry_names_the_ppn_row() {
        let g: serde_json::Value = serde_json::from_str(&geometry()).expect("json");
        assert_eq!(g["page_bytes"], 16_384);
        assert_eq!(g["spare_bytes"], 64);
        assert_eq!(g["pages_per_block"], 256);
        assert_eq!(g["blocks_per_ce"], 2128);
        assert_eq!(g["ce_per_bus"], 1);
        assert_eq!(g["buses"], 2);
        assert_eq!(g["chip_id"], CHIP_ID);
        assert_eq!(g["storage_format"], "nand-xor-ff-v2");
    }

    #[test]
    fn create_writes_blank_chips() -> Result<()> {
        let dir = temp("create");
        create(&dir)?;
        assert!(dir.join("geometry.json").is_file());
        for name in ["bus0-ce0.pages", "bus1-ce0.pages"] {
            let path = dir.join(name);
            let file = std::fs::File::open(&path).map_err(crate::Error::from)?;
            assert_eq!(file.metadata().map_err(crate::Error::from)?.len(), chip_bytes());
            // stored XOR 0xff, so a blank record is zeros: the page reads erased
            let mut record = vec![0u8; RECORD_BYTES];
            crate::posio::read_exact_at(&file, &mut record, 0).map_err(crate::Error::from)?;
            assert!(record.iter().all(|&b| b == 0), "{name} is not blank");
        }
        assert!(create(&dir).is_err(), "a store is never written over");
        std::fs::remove_dir_all(&dir).map_err(crate::Error::from)?;
        Ok(())
    }
}
