import { cn } from "@/lib/utils";
import { Search } from "lucide-react";
import { Button } from "./ui/button";
import { Input } from "./ui/input";
import { useState, useMemo, useRef } from "react";

type ListPaneProps<T> = {
  items: T[];
  listItems: () => void;
  clearItems?: () => void;
  setSelectedItem: (item: T) => void;
  isSelected?: (item: T) => boolean;
  // [spring-ai-mcp-inspector PATCH] #431: opt in to named native row buttons.
  getItemButtonLabel?: (item: T) => string;
  renderItem: (item: T) => React.ReactNode;
  title: string;
  buttonText: string;
  isButtonDisabled?: boolean;
};

const ListPane = <T extends object>({
  items,
  listItems,
  clearItems,
  setSelectedItem,
  isSelected,
  getItemButtonLabel,
  renderItem,
  title,
  buttonText,
  isButtonDisabled,
}: ListPaneProps<T>) => {
  const Row = getItemButtonLabel ? "button" : "div";
  const [searchQuery, setSearchQuery] = useState("");
  const [isSearchExpanded, setIsSearchExpanded] = useState(false);
  const searchInputRef = useRef<HTMLInputElement>(null);

  const filteredItems = useMemo(() => {
    if (!searchQuery.trim()) return items;

    return items.filter((item) => {
      const searchableText = [
        (item as { name?: string }).name || "",
        (item as { description?: string }).description || "",
      ]
        .join(" ")
        .toLowerCase();
      return searchableText.includes(searchQuery.toLowerCase());
    });
  }, [items, searchQuery]);

  const handleSearchClick = () => {
    setIsSearchExpanded(true);
    setTimeout(() => {
      searchInputRef.current?.focus();
    }, 100);
  };

  const handleSearchBlur = () => {
    if (!searchQuery.trim()) {
      setIsSearchExpanded(false);
    }
  };

  return (
    <div
      className="bg-card border border-border rounded-lg shadow max-h-[24vh] overflow-y-auto sm:max-h-none sm:overflow-y-visible"
      data-testid="tools-list-pane"
    >
      {/* [spring-ai-mcp-inspector PATCH] Tools list pane (#58): data-testid
          anchor for Selenide geometry assertions on the responsive grid.
          Below `sm` the pane is height-bounded with internal scrolling
          (max-h-[24vh]): at a 375x667 phone the accepted mobile contract
          (plan v10) requires the list and detail rects to fit the viewport
          at scrollY=0 after listing tools, so a 22-row tool list cannot grow
          to its natural height below the folded config sidebar + wrapped tab
          bar; the row area scrolls inside the bounded pane instead. */}
      <div className="p-4 border-b border-gray-200 dark:border-border">
        <div className="flex items-center justify-between gap-4">
          <h3 className="font-semibold dark:text-white flex-shrink-0">
            {title}
          </h3>
          <div className="flex items-center justify-end min-w-0 flex-1">
            {!isSearchExpanded ? (
              <button
                name="search"
                aria-label="Search"
                data-testid="search-button"
                onClick={handleSearchClick}
                className="p-2 hover:bg-gray-100 dark:hover:bg-secondary rounded-md transition-all duration-300 ease-in-out"
              >
                {/* [spring-ai-mcp-inspector PATCH] Search button (#58):
                    data-testid anchor for the Selenide clickability check. */}
                <Search className="w-4 h-4 text-muted-foreground" />
              </button>
            ) : (
              <div className="flex items-center w-full max-w-xs">
                <div className="relative w-full">
                  {/* [spring-ai-mcp-inspector PATCH] Search input (#58):
                      data-testid anchor for the Selenide filter test. */}
                  <Search className="absolute left-3 top-1/2 transform -translate-y-1/2 w-4 h-4 text-muted-foreground pointer-events-none z-10" />
                  <Input
                    ref={searchInputRef}
                    name="search"
                    data-testid="search-input"
                    type="text"
                    placeholder="Search..."
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    onBlur={handleSearchBlur}
                    className="pl-10 w-full transition-all duration-300 ease-in-out"
                  />
                </div>
              </div>
            )}
          </div>
        </div>
      </div>
      <div className="p-4">
        <Button
          variant="outline"
          className="w-full mb-4"
          onClick={listItems}
          disabled={isButtonDisabled}
        >
          {buttonText}
        </Button>
        {clearItems && (
          <Button
            variant="outline"
            className="w-full mb-4"
            onClick={clearItems}
            disabled={items.length === 0}
          >
            Clear
          </Button>
        )}
        <div className="space-y-2 overflow-y-auto max-h-96">
          {/* [spring-ai-mcp-inspector PATCH] Selected row (#276): the row for
              which isSelected(item) returns true gets the bg-muted marker;
              upstream rows had no selection state. The hover backgrounds
              apply only to unselected rows, so they never paint over the
              marker, and the selected row carries aria-current="true" for
              assistive tech. */}
          {filteredItems.map((item, index) => {
            const label = getItemButtonLabel?.(item);
            return (
              <Row
                key={label ?? index}
                type={Row === "button" ? "button" : undefined}
                data-testid={`tool-row-${index}`}
                aria-label={label}
                aria-current={isSelected?.(item) ? true : undefined}
                className={cn(
                  "flex items-center py-2 px-4 rounded cursor-pointer",
                  Row === "button" &&
                    "w-full text-left focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
                  isSelected?.(item)
                    ? "bg-muted"
                    : "hover:bg-gray-50 dark:hover:bg-secondary",
                )}
                onClick={() => setSelectedItem(item)}
              >
                {/* [spring-ai-mcp-inspector PATCH] Tool row (#58): data-testid
                    anchor (tool-row-<index>) for the Selenide row-selection
                    test. */}
                {renderItem(item)}
              </Row>
            );
          })}
          {filteredItems.length === 0 && searchQuery && items.length > 0 && (
            <div className="text-center py-4 text-muted-foreground">
              No items found matching &quot;{searchQuery}&quot;
            </div>
          )}
        </div>
      </div>
    </div>
  );
};

export default ListPane;
