# BigEnder (Fabric, Minecraft 26.3)
- /ec or /enderchest, or right-click an ender chest block (sneak to skip): your own 54-slot ender chest
- /ec <player> (ops): another online player's big ender chest, live-synced
- /invsee <player> (ops): live view of their inventory. Armor + offhand are a separate row at the top,
  then a divider, then main inventory and hotbar.
Replaces the InvSee mod, so remove that jar. Online players only.
Config: config/bigender.json
  opCanTakeItemsFromOthers: ender chests, true = ops can edit, false = view only
  opCanEditInventories: /invsee, true = ops can edit, false = view only
