import {
  render,
  screen,
  fireEvent,
  waitFor,
  within,
} from "@testing-library/react";
import "@testing-library/jest-dom";
import { toast } from "@/lib/hooks/useToast";
import { Tabs } from "../ui/tabs";
import ResourcesTab from "../ResourcesTab";
import { ResourceTemplate, Resource } from "@modelcontextprotocol/sdk/types.js";

// Mock the hooks and components
jest.mock("@/lib/hooks/useToast", () => ({ toast: jest.fn() }));

jest.mock("@/lib/hooks/useCompletionState", () => ({
  useCompletionState: () => ({
    completions: {},
    clearCompletions: jest.fn(),
    requestCompletions: jest.fn(),
  }),
}));

jest.mock("../JsonView", () => {
  return function MockJsonView({ data }: { data: string }) {
    return <div data-testid="json-view">{data}</div>;
  };
});

jest.mock("@/components/ui/combobox", () => ({
  Combobox: ({
    id,
    value,
    onChange,
    placeholder,
  }: {
    id: string;
    value: string;
    onChange: (value: string) => void;
    placeholder: string;
  }) => (
    <input
      id={id}
      value={value || ""}
      onChange={(e) => onChange(e.target.value)}
      placeholder={placeholder}
      data-testid={`combobox-${id}`}
    />
  ),
}));

jest.mock("@/components/ui/label", () => ({
  Label: ({
    htmlFor,
    children,
  }: {
    htmlFor: string;
    children: React.ReactNode;
  }) => (
    <label htmlFor={htmlFor} data-testid={`label-${htmlFor}`}>
      {children}
    </label>
  ),
}));

jest.mock("@/components/ui/button", () => ({
  Button: ({
    children,
    onClick,
    disabled,
    ...props
  }: {
    children: React.ReactNode;
    onClick?: () => void;
    disabled?: boolean;
    [key: string]: unknown;
  }) => (
    <button
      onClick={onClick}
      disabled={disabled}
      data-testid="button"
      {...props}
    >
      {children}
    </button>
  ),
}));

describe("ResourcesTab - Template Query Parameters", () => {
  const mockListResources = jest.fn();
  const mockClearResources = jest.fn();
  const mockListResourceTemplates = jest.fn();
  const mockClearResourceTemplates = jest.fn();
  const mockReadResource = jest.fn();
  const mockSetSelectedResource = jest.fn();
  const mockHandleCompletion = jest.fn();
  const mockSubscribeToResource = jest.fn();
  const mockUnsubscribeFromResource = jest.fn();

  const mockResourceTemplate: ResourceTemplate = {
    name: "Users API",
    uriTemplate: "test://users{?name,limit,offset}",
    description: "Fetch users with optional filtering and pagination",
  };

  const mockResource: Resource = {
    uri: "test://users?name=john&limit=10&offset=0",
    name: "Users Resource",
    description: "Expanded users resource",
  };

  const defaultProps = {
    resources: [],
    resourceTemplates: [mockResourceTemplate],
    listResources: mockListResources,
    clearResources: mockClearResources,
    listResourceTemplates: mockListResourceTemplates,
    clearResourceTemplates: mockClearResourceTemplates,
    readResource: mockReadResource,
    selectedResource: null,
    setSelectedResource: mockSetSelectedResource,
    handleCompletion: mockHandleCompletion,
    completionsSupported: true,
    resourceContent: "",
    nextCursor: undefined,
    nextTemplateCursor: undefined,
    error: null,
    resourceSubscriptionsSupported: false,
    resourceSubscriptions: new Set<string>(),
    subscribeToResource: mockSubscribeToResource,
    unsubscribeFromResource: mockUnsubscribeFromResource,
  };

  const renderResourcesTab = (props = {}) =>
    render(
      <Tabs defaultValue="resources">
        <ResourcesTab {...defaultProps} {...props} />
      </Tabs>,
    );

  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("should parse and display template variables from URI template", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Check that input fields are rendered for each template variable
    expect(screen.getByTestId("combobox-name")).toBeInTheDocument();
    expect(screen.getByTestId("combobox-limit")).toBeInTheDocument();
    expect(screen.getByTestId("combobox-offset")).toBeInTheDocument();
  });

  it("should display template description when template is selected", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    expect(
      screen.getByText("Fetch users with optional filtering and pagination"),
    ).toBeInTheDocument();
  });

  it("should handle template value changes", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Find and fill template value inputs
    const nameInput = screen.getByTestId("combobox-name");
    const limitInput = screen.getByTestId("combobox-limit");
    const offsetInput = screen.getByTestId("combobox-offset");

    fireEvent.change(nameInput, { target: { value: "john" } });
    fireEvent.change(limitInput, { target: { value: "10" } });
    fireEvent.change(offsetInput, { target: { value: "0" } });

    expect(nameInput).toHaveValue("john");
    expect(limitInput).toHaveValue("10");
    expect(offsetInput).toHaveValue("0");
  });

  it("should expand template and read resource when Read Resource button is clicked", async () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Fill template values
    const nameInput = screen.getByTestId("combobox-name");
    const limitInput = screen.getByTestId("combobox-limit");
    const offsetInput = screen.getByTestId("combobox-offset");

    fireEvent.change(nameInput, { target: { value: "john" } });
    fireEvent.change(limitInput, { target: { value: "10" } });
    fireEvent.change(offsetInput, { target: { value: "0" } });

    // Click Read Resource button
    const readResourceButton = screen.getByText("Read Resource");
    expect(readResourceButton).not.toBeDisabled();

    fireEvent.click(readResourceButton);

    // Verify that readResource was called with the expanded URI
    expect(mockReadResource).toHaveBeenCalledWith(
      "test://users?name=john&limit=10&offset=0",
    );

    // Verify that setSelectedResource was called with the expanded resource
    expect(mockSetSelectedResource).toHaveBeenCalledWith({
      uri: "test://users?name=john&limit=10&offset=0",
      name: "test://users?name=john&limit=10&offset=0",
    });
  });

  it("should disable Read Resource button when no template values are provided", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Read Resource button should be disabled when no values are provided
    const readResourceButton = screen.getByText("Read Resource");
    expect(readResourceButton).toBeDisabled();
  });

  it("should handle partial template values correctly", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Fill only some template values
    const nameInput = screen.getByTestId("combobox-name");
    fireEvent.change(nameInput, { target: { value: "john" } });

    // Read Resource button should be enabled with partial values
    const readResourceButton = screen.getByText("Read Resource");
    expect(readResourceButton).not.toBeDisabled();

    fireEvent.click(readResourceButton);

    // Should expand with only the provided values
    expect(mockReadResource).toHaveBeenCalledWith("test://users?name=john");
  });

  it("should handle special characters in template values", () => {
    renderResourcesTab();

    // Click on the resource template to select it
    fireEvent.click(screen.getByText("Users API"));

    // Fill template values with special characters
    const nameInput = screen.getByTestId("combobox-name");
    fireEvent.change(nameInput, { target: { value: "john doe" } });

    fireEvent.click(screen.getByText("Read Resource"));

    // Should properly encode special characters
    expect(mockReadResource).toHaveBeenCalledWith(
      "test://users?name=john%20doe",
    );
  });

  it("should clear template values when switching between templates", () => {
    const anotherTemplate: ResourceTemplate = {
      name: "Posts API",
      uriTemplate: "test://posts{?author,category}",
      description: "Fetch posts by author and category",
    };

    renderResourcesTab({
      resourceTemplates: [mockResourceTemplate, anotherTemplate],
    });

    // Select first template and fill values
    fireEvent.click(screen.getByText("Users API"));
    const nameInput = screen.getByTestId("combobox-name");
    fireEvent.change(nameInput, { target: { value: "john" } });

    // Switch to second template
    fireEvent.click(screen.getByText("Posts API"));

    // Should show new template fields and clear previous values
    expect(screen.getByTestId("combobox-author")).toBeInTheDocument();
    expect(screen.getByTestId("combobox-category")).toBeInTheDocument();
    expect(screen.queryByTestId("combobox-name")).not.toBeInTheDocument();
  });

  it("should display resource content when a resource is selected", () => {
    const resourceContent = '{"users": [{"id": 1, "name": "John"}]}';

    renderResourcesTab({
      selectedResource: mockResource,
      resourceContent: resourceContent,
    });

    expect(screen.getByTestId("json-view")).toBeInTheDocument();
    expect(screen.getByText(resourceContent)).toBeInTheDocument();
  });

  it("should show alert when no resource or template is selected", () => {
    renderResourcesTab();

    expect(
      screen.getByText(
        "Select a resource or template from the list to view its contents",
      ),
    ).toBeInTheDocument();
  });

  // [spring-ai-mcp-inspector PATCH] Copy resource text without formatting (#430).
  describe("Resource preview clipboard", () => {
    const writeText = jest.fn().mockResolvedValue(undefined);

    beforeEach(() => {
      Object.defineProperty(navigator, "clipboard", {
        configurable: true,
        value: { writeText },
      });
    });

    afterEach(() => {
      Reflect.deleteProperty(navigator, "clipboard");
    });

    it.each([
      ["text/plain", '  café "quoted"\nline\\n🧪\n\n'],
      ["text/markdown", "# Heading\n\n**bold** and `code`\n"],
      ["application/json", '{\n  "a": [1,  2], "b": "\\n"\n}\n'],
      ["text/plain", ""],
    ])("copies the exact %s content", async (mimeType, text) => {
      renderResourcesTab({
        selectedResource: mockResource,
        resourceContent: {
          contents: [{ uri: mockResource.uri, mimeType, text }],
        },
      });

      fireEvent.click(screen.getByRole("button", { name: "Copy" }));

      expect(writeText).toHaveBeenCalledTimes(1);
      expect(writeText).toHaveBeenCalledWith(text);
      await waitFor(() =>
        expect(toast).toHaveBeenCalledWith({ title: "Resource text copied" }),
      );
    });

    it("copies only the clicked text item in a mixed response", async () => {
      renderResourcesTab({
        selectedResource: mockResource,
        resourceContent: {
          contents: [
            { uri: "test://one", text: "first" },
            { uri: "test://blob", blob: "YWJj" },
            { uri: "test://two", text: "second" },
          ],
        },
      });

      const buttons = screen.getAllByRole("button", { name: "Copy" });
      expect(buttons).toHaveLength(2);
      fireEvent.click(buttons[1]);

      expect(writeText).toHaveBeenCalledTimes(1);
      expect(writeText).toHaveBeenCalledWith("second");
      await waitFor(() => expect(toast).toHaveBeenCalled());
    });

    it("reports clipboard failure without announcing success", async () => {
      writeText.mockRejectedValueOnce(new Error("Permission denied"));
      renderResourcesTab({
        selectedResource: mockResource,
        resourceContent: { contents: [{ uri: mockResource.uri, text: "text" }] },
      });

      fireEvent.click(screen.getByRole("button", { name: "Copy" }));

      await waitFor(() =>
        expect(toast).toHaveBeenCalledWith({
          title: "Could not copy resource text",
          variant: "destructive",
        }),
      );
      expect(toast).toHaveBeenCalledTimes(1);
    });

    it("keeps the PNG image and download without offering Copy", () => {
      renderResourcesTab({
        selectedResource: mockResource,
        resourceContent: {
          contents: [{ uri: "test://logo.png", mimeType: "image/png", blob: "YWJj" }],
        },
      });

      expect(
        screen.queryByRole("button", { name: "Copy" }),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("img", { name: "logo.png" })).toBeVisible();
      expect(
        screen.getByRole("link", { name: "Download logo.png" }),
      ).toHaveAttribute("download", "logo.png");
    });
  });

  describe("Responsive layout", () => {
    // [spring-ai-mcp-inspector PATCH] Resources content grid (#296):
    // upstream hard-codes three side-by-side columns, which squeeze each
    // pane to ~110px at a 375px phone. The local fix stacks the grid into
    // one full-width column below the `md` (768px) breakpoint and keeps
    // three columns at and above it; the testid anchors let Selenide
    // assert the geometry deterministically.
    it("should stack the resources content grid below the md breakpoint", () => {
      renderResourcesTab();

      const grid = screen.getByTestId("resources-content-grid");
      expect(grid).toHaveClass("grid-cols-1");
      expect(grid).toHaveClass("md:grid-cols-3");
    });

    // [spring-ai-mcp-inspector PATCH] Resources tab test guards (PR #346
    // owner review): pin the exact column class set of the content grid
    // so a stray breakpoint variant (a live sm:grid-cols-3 mutant) fails
    // jest too, cover the selected-resource preview pane order below the
    // two list panes and the resource read error state, and pin the same
    // geometry plus the 1280px three-column layout in the Selenide IT.
    // See NOTICE.d/resources-preview-tests.txt.
    it("should pin the exact column class set so no stray breakpoint variant survives", () => {
      renderResourcesTab();

      const grid = screen.getByTestId("resources-content-grid");
      const columnClasses = grid.className
        .split(/\s+/)
        .filter((cls) => cls.includes("grid-cols-"));
      expect(columnClasses).toEqual(["grid-cols-1", "md:grid-cols-3"]);
    });
  });

  describe("Selected resource preview and error states", () => {
    // DOM order is the visual order in the stacked (< md) layout, so the
    // preview pane must come after both list panes: at 375px it renders
    // below them, and the Selenide IT asserts the same geometry live.
    it("renders the selected-resource preview pane below both list panes", () => {
      renderResourcesTab({
        selectedResource: mockResource,
        resourceContent: '{"users": [{"id": 1, "name": "John"}]}',
      });

      const grid = screen.getByTestId("resources-content-grid");
      const panes = Array.from(grid.children) as HTMLElement[];
      // the preview pane is the third grid child in DOM order (same anchor
      // the Selenide IT uses for its 375px geometry assertion)
      const preview = panes[2];
      const listPanes = screen.getAllByTestId("tools-list-pane");

      expect(preview).toBeDefined();
      expect(panes.indexOf(preview)).toBe(2);
      expect(panes.indexOf(listPanes[0])).toBeLessThan(panes.indexOf(preview));
      expect(panes.indexOf(listPanes[1])).toBeLessThan(panes.indexOf(preview));
      expect(within(preview).getByTestId("json-view")).toBeInTheDocument();
    });

    it("renders the error alert in the preview pane when the resource read fails", () => {
      renderResourcesTab({
        selectedResource: mockResource,
        error: "boom: resource read failed",
      });

      // the preview pane is the third grid child in DOM order
      const grid = screen.getByTestId("resources-content-grid");
      const preview = grid.children[2] as HTMLElement;
      expect(within(preview).getByText("Error")).toBeInTheDocument();
      expect(
        within(preview).getByText("boom: resource read failed"),
      ).toBeInTheDocument();
      expect(
        within(preview).queryByTestId("json-view"),
      ).not.toBeInTheDocument();
    });
  });
});
